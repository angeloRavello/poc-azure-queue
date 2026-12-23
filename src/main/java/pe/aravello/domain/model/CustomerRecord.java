package pe.aravello.domain.model;

import pe.aravello.domain.exception.InvalidMessageException;

/**
 * Business view of one inbound row, built by a {@code RecordParser}. Holds sensitive data in
 * clear text, so {@link #toString()} masks it: a record can be logged without leaking it.
 *
 * @param customerId     customer identifier
 * @param documentNumber identity document number (sensitive)
 * @param cardNumber     payment card number (sensitive)
 */
public record CustomerRecord(String customerId, String documentNumber, String cardNumber) {

    public CustomerRecord {
        requireText(customerId, "customerId");
        requireText(documentNumber, "documentNumber");
        requireText(cardNumber, "cardNumber");
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new InvalidMessageException(field + " is required");
        }
    }

    @Override
    public String toString() {
        return "CustomerRecord[customerId=" + customerId
                + ", documentNumber=" + mask(documentNumber)
                + ", cardNumber=" + mask(cardNumber) + "]";
    }

    /** Keeps only the last 4 characters, as is usual for card numbers. */
    static String mask(String value) {
        int visible = Math.min(4, value.length() / 4);
        return "*".repeat(value.length() - visible) + value.substring(value.length() - visible);
    }
}
