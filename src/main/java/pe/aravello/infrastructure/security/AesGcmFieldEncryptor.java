package pe.aravello.infrastructure.security;

import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import pe.aravello.application.port.out.FieldEncryptor;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * AES-256-GCM: authenticated encryption, so a tampered value fails to decrypt instead of
 * yielding garbage. Every call uses a fresh random 12-byte IV, so equal inputs give different
 * outputs. The field name is bound as additional authenticated data (AAD), so a value moved to
 * another field fails to decrypt. Output format: {@code v1:} + Base64(IV + ciphertext + 16-byte
 * tag); decrypting needs the key, the IV from the value and the same field name as AAD. The
 * version prefix leaves room to rotate keys or algorithms without breaking consumers.
 *
 * <p>{@code @Startup} builds the bean at boot, so a missing or malformed key stops the app at
 * startup instead of failing the first message.
 */
@Startup
@ApplicationScoped
public class AesGcmFieldEncryptor implements FieldEncryptor {

    static final String VERSION_PREFIX = "v1:";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecretKey key;
    private final SecureRandom random = new SecureRandom();

    public AesGcmFieldEncryptor(EncryptionProperties properties) {
        this.key = decodeKey(properties.key());
    }

    @Override
    public String encrypt(String field, String plaintext) {
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        try {
            // Cipher is not thread-safe: one instance per call.
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(field.getBytes(StandardCharsets.UTF_8));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] out = ByteBuffer.allocate(iv.length + ciphertext.length).put(iv).put(ciphertext).array();
            return VERSION_PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Field encryption failed", e);
        }
    }

    /** Reverse of {@link #encrypt}. Consumers of the event do this; here it backs the tests. */
    String decrypt(String field, String encrypted) {
        if (!encrypted.startsWith(VERSION_PREFIX)) {
            throw new IllegalArgumentException("Unsupported encrypted value format");
        }
        byte[] in = Base64.getDecoder().decode(encrypted.substring(VERSION_PREFIX.length()));
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, in, 0, IV_BYTES));
            cipher.updateAAD(field.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(in, IV_BYTES, in.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Field decryption failed", e);
        }
    }

    private static SecretKey decodeKey(String base64Key) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64Key);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("app.encryption.key is not valid Base64");
        }
        if (bytes.length != KEY_BYTES) {
            throw new IllegalArgumentException("app.encryption.key must decode to " + KEY_BYTES + " bytes, got " + bytes.length);
        }
        return new SecretKeySpec(bytes, "AES");
    }
}
