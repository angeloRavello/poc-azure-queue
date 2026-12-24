package pe.aravello.infrastructure.security;

import io.smallrye.config.ConfigMapping;

/** Field encryption settings ({@code app.encryption.*}). */
@ConfigMapping(prefix = "app.encryption")
public interface EncryptionProperties {

    /**
     * AES-256 key, Base64-encoded (32 bytes once decoded). Comes from a secret, never from the
     * repository. Generate one with {@code openssl rand -base64 32}.
     */
    String key();
}
