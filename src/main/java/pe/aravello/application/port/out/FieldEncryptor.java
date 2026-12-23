package pe.aravello.application.port.out;

/** Encrypts a single field value before it leaves the worker. */
public interface FieldEncryptor {

    /**
     * @param field     name of the field, bound to the ciphertext: a value encrypted for one field
     *                  fails to decrypt as another, so swapped values are detected
     * @param plaintext value to encrypt
     */
    String encrypt(String field, String plaintext);
}
