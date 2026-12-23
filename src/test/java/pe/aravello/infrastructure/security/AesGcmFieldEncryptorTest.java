package pe.aravello.infrastructure.security;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AesGcmFieldEncryptorTest {

    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);

    private static AesGcmFieldEncryptor encryptor(String key) {
        return new AesGcmFieldEncryptor(() -> key);
    }

    @Test
    void roundTrips() {
        AesGcmFieldEncryptor encryptor = encryptor(KEY);

        String encrypted = encryptor.encrypt("4111111111111111");

        assertTrue(encrypted.startsWith(AesGcmFieldEncryptor.VERSION_PREFIX));
        assertEquals("4111111111111111", encryptor.decrypt(encrypted));
    }

    @Test
    void sameInputGivesDifferentOutputs() {
        AesGcmFieldEncryptor encryptor = encryptor(KEY);

        assertNotEquals(encryptor.encrypt("12345678"), encryptor.encrypt("12345678"));
    }

    @Test
    void tamperedValueFailsToDecrypt() {
        AesGcmFieldEncryptor encryptor = encryptor(KEY);
        byte[] raw = Base64.getDecoder().decode(encryptor.encrypt("12345678").substring(3));
        raw[raw.length - 1] ^= 1;
        String tampered = AesGcmFieldEncryptor.VERSION_PREFIX + Base64.getEncoder().encodeToString(raw);

        assertThrows(IllegalStateException.class, () -> encryptor.decrypt(tampered));
    }

    @Test
    void anotherKeyCannotDecrypt() {
        String encrypted = encryptor(KEY).encrypt("12345678");
        byte[] other = new byte[32];
        other[0] = 1;

        assertThrows(IllegalStateException.class,
                () -> encryptor(Base64.getEncoder().encodeToString(other)).decrypt(encrypted));
    }

    @Test
    void rejectsAKeyOfTheWrongSize() {
        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> encryptor(shortKey));

        assertEquals("encryption.key must decode to 32 bytes, got 16", e.getMessage());
    }

    @Test
    void rejectsAKeyThatIsNotBase64() {
        assertThrows(IllegalArgumentException.class, () -> encryptor("not base64!"));
    }
}
