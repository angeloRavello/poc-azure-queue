package pe.aravello.application.port.out;

/** Encrypts a single field value before it leaves the worker. */
public interface FieldEncryptor {

    String encrypt(String plaintext);
}
