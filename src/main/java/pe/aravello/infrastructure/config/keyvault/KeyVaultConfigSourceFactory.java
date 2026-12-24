package pe.aravello.infrastructure.config.keyvault;

import com.azure.core.credential.TokenCredential;
import com.azure.core.http.HttpClient;
import com.azure.core.http.jdk.httpclient.JdkHttpClientBuilder;
import com.azure.core.http.policy.ExponentialBackoffOptions;
import com.azure.core.http.policy.RetryOptions;
import com.azure.identity.WorkloadIdentityCredentialBuilder;
import com.azure.security.keyvault.secrets.SecretClient;
import com.azure.security.keyvault.secrets.SecretClientBuilder;
import io.quarkus.runtime.ExecutionMode;
import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.ConfigValue;
import io.smallrye.config.PropertiesConfigSource;
import lombok.extern.jbosslog.JBossLog;
import org.eclipse.microprofile.config.spi.ConfigSource;

import java.time.Duration;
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
 * <p>Authentication is AKS workload identity only ({@code WorkloadIdentityCredential}, from the
 * {@code AZURE_CLIENT_ID}, {@code AZURE_TENANT_ID} and {@code AZURE_FEDERATED_TOKEN_FILE} variables
 * the webhook injects), so no credential is stored anywhere. {@code DefaultAzureCredential} is not
 * used: on a misconfigured pod it would fall through to managed identity and developer tools, which
 * is slower and ends in an error listing every credential. Secrets are read once: a rotated secret
 * reaches the app on the next pod restart.
 *
 * <p>Timeouts and retries are short so a slow or unreachable vault or Entra ID fails within seconds,
 * inside the pod's startup probe, instead of after the SDK defaults (60 s per try, 3 retries).
 */
@JBossLog
public class KeyVaultConfigSourceFactory implements ConfigSourceFactory {

    static final String URL = "app.key-vault.url";
    static final String SECRET_NAMES = "app.key-vault.secret-names";
    static final String EXPOSED_PREFIX = "app.key-vault.secrets.";
    static final String SOURCE_NAME = "AzureKeyVaultConfigSource";
    // Between application.yml (255) and environment variables (300). It rarely matters: nothing
    // else defines app.key-vault.secrets.*, and application.yml puts each secret's env var first.
    static final int ORDINAL = 275;

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(10);
    static final int MAX_RETRIES = 2;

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

        UnaryOperator<String> reader;
        try {
            reader = secretReaderFactory.apply(url);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Cannot create the Azure Key Vault client for " + url
                    + "; check the workload identity variables of the pod", e);
        }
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
        // Explicit client: no ServiceLoader lookup of an HTTP client while config is bootstrapping.
        HttpClient httpClient = new JdkHttpClientBuilder()
                .connectionTimeout(CONNECT_TIMEOUT)
                .responseTimeout(RESPONSE_TIMEOUT)
                .build();
        RetryOptions retry = new RetryOptions(new ExponentialBackoffOptions()
                .setMaxRetries(MAX_RETRIES)
                .setBaseDelay(Duration.ofMillis(500))
                .setMaxDelay(Duration.ofSeconds(2)));
        TokenCredential credential = new WorkloadIdentityCredentialBuilder()
                .httpClient(httpClient)
                .retryOptions(retry)
                .build();
        SecretClient client = new SecretClientBuilder()
                .vaultUrl(url)
                .credential(credential)
                .httpClient(httpClient)
                .retryOptions(retry)
                .buildClient();
        return name -> client.getSecret(name).getValue();
    }
}
