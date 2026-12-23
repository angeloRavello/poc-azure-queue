package pe.aravello.infrastructure.parsing;

import jakarta.enterprise.context.ApplicationScoped;
import pe.aravello.application.port.out.RecordParser;
import pe.aravello.domain.exception.InvalidMessageException;
import pe.aravello.domain.model.CustomerRecord;

import java.util.regex.Pattern;

/**
 * Parses one row of fields separated by {@code |}. A row may have more fields than the ones
 * mapped here; the extra ones are ignored, so the producer can add fields at the end without
 * breaking the worker. Values are trimmed.
 *
 * <pre>customerId|documentNumber|cardNumber[|more fields...]</pre>
 *
 * To support another format, write another {@link RecordParser} and replace this bean.
 */
@ApplicationScoped
public class PipeDelimitedRecordParser implements RecordParser {

    static final String DELIMITER = "|";
    static final int CUSTOMER_ID = 0;
    static final int DOCUMENT_NUMBER = 1;
    static final int CARD_NUMBER = 2;
    static final int MIN_FIELDS = 3;

    private static final Pattern SPLITTER = Pattern.compile(Pattern.quote(DELIMITER));
    private static final Pattern TRAILING_LINE_BREAK = Pattern.compile("\\R\\z");

    @Override
    public CustomerRecord parse(String payload) {
        if (payload == null) {
            throw new InvalidMessageException("message is empty");
        }
        String row = TRAILING_LINE_BREAK.matcher(payload).replaceFirst("");
        if (row.isBlank()) {
            throw new InvalidMessageException("message is empty");
        }
        if (row.contains("\n") || row.contains("\r")) {
            throw new InvalidMessageException("expected one row, found several lines");
        }
        // Limit -1 keeps trailing empty fields, so "a|b|" is reported as a blank cardNumber.
        String[] fields = SPLITTER.split(row, -1);
        if (fields.length < MIN_FIELDS) {
            throw new InvalidMessageException("expected at least " + MIN_FIELDS + " fields separated by '"
                    + DELIMITER + "', found " + fields.length);
        }
        return new CustomerRecord(
                fields[CUSTOMER_ID].trim(),
                fields[DOCUMENT_NUMBER].trim(),
                fields[CARD_NUMBER].trim());
    }
}
