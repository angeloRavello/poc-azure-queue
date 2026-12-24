package pe.aravello.infrastructure.config.keyvault;

import com.azure.identity.DefaultAzureCredentialBuilder;
import com.azure.security.keyvault.secrets.SecretClient;
import com.azure.security.keyvault.secrets.SecretClientBuilder;
import io.quarkus.runtime.ExecutionMode;
import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.ConfigValue;
import io.smallrye.config.PropertiesConfigSource;
import lombok.extern.jbosslog.JBossLog;
import org.eclipse.microprofile.config.spi.ConfigSource;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Reads the secrets listed in {@code app.key-vault.secret-names} from Azure Key Vault once, at
 * startup, and exposes each one as {@code app.key-vault.secrets.<secret-name>}.
 *
 * <p>It is a config source, not a CDI bean, because the {@code @ConfigMapping} interfaces that need
 * the secrets ({@code app.encryption.key}, ...) are validated before any bean exists.
 * {@code application.yml} points those keys at the exposed names, so which property takes which
 * secret stays visible in configuration.
 *
 * <p>Quarkus also calls config source factories while building the application (code generation
 * and augmentation), with {@link ExecutionMode#UNSET}. The factory does nothing then, so a build
 * never contacts Key Vault even if {@code KEY_VAULT_URL} is set on the build machine.
 *
 * <p>Disabled while {@code app.key-vault.url} is empty, which is the case for local runs and tests.
 * When enabled, a secret that cannot be read stops the startup: running without the encryption key
 * or the client secret would only fail later, message by message.
 *
 * <p>On AKS, {@code DefaultAzureCredential} uses workload identity (the {@code AZURE_CLIENT_ID},
 * {@code AZURE_TENANT_ID} and {@code AZURE_FEDERATED_TOKEN_FILE} variables the webhook injects), so
 * no credential is stored anywhere. Secrets are read once: a rotated secret reaches the app on the
 * next pod restart.
 */
@JBossLog
public class KeyVaultConfigSourceFactory implements ConfigSourceFactory {

    static final String URL = "app.key-vault.url";
    static final String SECRET_NAMES = "app.key-vault.secret-names";
    static final String EXPOSED_PREFIX = "app.key-vault.secrets.";
    static final String SOURCE_NAME = "AzureKeyVaultConfigSource";
    // Above application.yml (250) and below environment variables (300): an env var can still
    // override an exposed value, for example during an incident.
    static final int ORDINAL = 275;

    private final BooleanSupplier applicationRunning;
    private final Function<String, UnaryOperator<String>> secretReaderFactory;

    /** Used by {@link java.util.ServiceLoader}. */
    public KeyVaultConfigSourceFactory() {
        this(() -> ExecutionMode.current() != ExecutionMode.UNSET, KeyVaultConfigSourceFactory::secretClientReader);
    }

    /**
     * {@code applicationRunning} is false during the Quarkus build; {@code secretReaderFactory} turns
     * a vault URL into a function from secret name to value.
     */
    KeyVaultConfigSourceFactory(BooleanSupplier applicationRunning,
                                Function<String, UnaryOperator<String>> secretReaderFactory) {
        this.applicationRunning = applicationRunning;
        this.secretReaderFactory = secretReaderFactory;
    }

    @Override
    public Iterable<ConfigSource> getConfigSources(ConfigSourceContext context) {
        String url = valueOf(context, URL);
        if (url.isEmpty() || !applicationRunning.getAsBoolean()) {
            return List.of();
        }
        List<String> names = Arrays.stream(valueOf(context, SECRET_NAMES).split(","))
                .map(String::trim)
                .filter(name -> !name.isEmpty())
                .toList();
        if (names.isEmpty()) {
            throw new IllegalStateException(SECRET_NAMES + " is empty while " + URL + " is set");
        }

        UnaryOperator<String> reader = secretReaderFactory.apply(url);
        Map<String, String> values = new LinkedHashMap<>();
        for (String name : names) {
            values.put(EXPOSED_PREFIX + name, read(reader, name));
        }
        // Names only: never log a secret value.
        log.infof("Loaded %d secrets from Azure Key Vault %s: %s", names.size(), url, names);
        return List.of(new PropertiesConfigSource(values, SOURCE_NAME, ORDINAL));
    }

    private static String read(UnaryOperator<String> reader, String name) {
        String value;
        try {
            value = reader.apply(name);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Cannot read secret '" + name + "' from Azure Key Vault", e);
        }
        if (value == null || value.isEmpty()) {
            throw new IllegalStateException("Secret '" + name + "' in Azure Key Vault is empty");
        }
        return value;
    }

    private static String valueOf(ConfigSourceContext context, String name) {
        ConfigValue value = context.getValue(name);
        return value == null || value.getValue() == null ? "" : value.getValue().trim();
    }

    private static UnaryOperator<String> secretClientReader(String url) {
        SecretClient client = new SecretClientBuilder()
                .vaultUrl(url)
                .credential(new DefaultAzureCredentialBuilder().build())
                .buildClient();
        return name -> client.getSecret(name).getValue();
    }
}
