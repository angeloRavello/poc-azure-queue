package pe.aravello.infrastructure.logging;

import org.jboss.logging.MDC;
import pe.aravello.domain.model.MessageContext;

/**
 * Binds the message identifiers to the logging MDC for the current thread and removes them on
 * close. Use with try-with-resources on the thread that processes the message end to end.
 */
public final class MessageLogContext implements AutoCloseable {

    public static final String MESSAGE_ID = "messageId";
    public static final String CORRELATION_ID = "correlationId";

    private MessageLogContext() {
    }

    public static MessageLogContext open(MessageContext context) {
        MDC.put(MESSAGE_ID, context.messageId());
        MDC.put(CORRELATION_ID, context.correlationId());
        return new MessageLogContext();
    }

    @Override
    public void close() {
        MDC.remove(MESSAGE_ID);
        MDC.remove(CORRELATION_ID);
    }
}
