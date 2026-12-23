package pe.aravello.application.port.out;

import pe.aravello.domain.exception.InvalidMessageException;
import pe.aravello.domain.model.CustomerRecord;

/** Converts the raw text of an inbound message into a {@link CustomerRecord}. */
public interface RecordParser {

    /**
     * @throws InvalidMessageException if the text does not have the expected format; the message
     *                                 is then diverted without retries
     */
    CustomerRecord parse(String payload);
}
