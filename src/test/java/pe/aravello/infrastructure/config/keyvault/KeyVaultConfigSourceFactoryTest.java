package pe.aravello.infrastructure.config.keyvault;

import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigValue;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KeyVaultConfigSourceFactoryTest {

    private static final String VAULT = "https://kv-test.vault.azure.net";

    private final Map<String, String> vault = new HashMap<>(Map.of(
            "encryption-key", "a2V5",
            "auth-client-secret", "s3cret"));
    private final List<String> openedVaults = new ArrayList<>();
    private final Function<String, UnaryOperator<String>> readerFactory = url -> {
        openedVaults.add(url);
        return name -> {
            if (!vault.containsKey(name)) {
                throw new IllegalArgumentException("SecretNotFound");
            }
            return vault.get(name);
        };
    };
    private final KeyVaultConfigSourceFactory factory = new KeyVaultConfigSourceFactory(() -> true, readerFactory);

    @Test
    void disabledWhenTheUrlIsMissingOrBlank() {
        assertFalse(factory.getConfigSources(context(Map.of())).iterator().hasNext());
        assertFalse(factory.getConfigSources(context(Map.of(KeyVaultConfigSourceFactory.URL, "  "))).iterator().hasNext());
        assertTrue(openedVaults.isEmpty());
    }

    @Test
    void neverContactsTheVaultDuringTheQuarkusBuild() {
        KeyVaultConfigSourceFactory building = new KeyVaultConfigSourceFactory(() -> false, readerFactory);

        assertFalse(building.getConfigSources(context(Map.of(
                KeyVaultConfigSourceFactory.URL, VAULT,
                KeyVaultConfigSourceFactory.SECRET_NAMES, "encryption-key"))).iterator().hasNext());
        assertTrue(openedVaults.isEmpty());
    }

    @Test
    void exposesEachListedSecretUnderTheAppPrefix() {
        ConfigSource source = single(factory.getConfigSources(context(Map.of(
                KeyVaultConfigSourceFactory.URL, VAULT,
                KeyVaultConfigSourceFactory.SECRET_NAMES, " encryption-key , auth-client-secret ,"))));

        assertEquals(List.of(VAULT), openedVaults);
        assertEquals("a2V5", source.getValue("app.key-vault.secrets.encryption-key"));
        assertEquals("s3cret", source.getValue("app.key-vault.secrets.auth-client-secret"));
        assertEquals(2, source.getPropertyNames().size());
        assertEquals(KeyVaultConfigSourceFactory.ORDINAL, source.getOrdinal());
    }

    @Test
    void failsWhenAListedSecretCannotBeRead() {
        ConfigSourceContext context = context(Map.of(
                KeyVaultConfigSourceFactory.URL, VAULT,
                KeyVaultConfigSourceFactory.SECRET_NAMES, "encryption-key,missing"));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> factory.getConfigSources(context));

        assertEquals("Cannot read secret 'missing' from Azure Key Vault", e.getMessage());
        assertEquals("SecretNotFound", e.getCause().getMessage());
    }

    @Test
    void failsWithAClearMessageWhenTheClientCannotBeCreated() {
        KeyVaultConfigSourceFactory noIdentity = new KeyVaultConfigSourceFactory(() -> true, url -> {
            throw new IllegalArgumentException("Must provide non-null values for client id");
        });
        ConfigSourceContext context = context(Map.of(
                KeyVaultConfigSourceFactory.URL, VAULT,
                KeyVaultConfigSourceFactory.SECRET_NAMES, "encryption-key"));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> noIdentity.getConfigSources(context));

        assertTrue(e.getMessage().startsWith("Cannot create the Azure Key Vault client for " + VAULT));
        assertEquals("Must provide non-null values for client id", e.getCause().getMessage());
    }

    @Test
    void failsWhenASecretIsEmpty() {
        vault.put("encryption-key", "");
        ConfigSourceContext context = context(Map.of(
                KeyVaultConfigSourceFactory.URL, VAULT,
                KeyVaultConfigSourceFactory.SECRET_NAMES, "encryption-key"));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> factory.getConfigSources(context));

        assertEquals("Secret 'encryption-key' in Azure Key Vault is empty", e.getMessage());
    }

    @Test
    void failsWhenEnabledWithoutSecretNames() {
        ConfigSourceContext context = context(Map.of(KeyVaultConfigSourceFactory.URL, VAULT));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> factory.getConfigSources(context));

        assertTrue(e.getMessage().startsWith(KeyVaultConfigSourceFactory.SECRET_NAMES + " is empty"));
        assertTrue(openedVaults.isEmpty());
    }

    private static ConfigSource single(Iterable<ConfigSource> sources) {
        List<ConfigSource> list = new ArrayList<>();
        sources.forEach(list::add);
        assertEquals(1, list.size());
        return list.get(0);
    }

    private static ConfigSourceContext context(Map<String, String> values) {
        ConfigSourceContext context = mock(ConfigSourceContext.class);
        when(context.getValue(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            return ConfigValue.builder().withName(name).withValue(values.get(name)).build();
        });
        return context;
    }
}
