package pe.aravello.infrastructure.messaging.mock;

import io.quarkus.arc.profile.IfBuildProfile;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import lombok.extern.jbosslog.JBossLog;
import pe.aravello.application.port.in.ProcessMessageUseCase;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingOutcome;
import pe.aravello.infrastructure.logging.MessageLogContext;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Feeds the processing flow over HTTP instead of from queue01, in the {@code mock-queue} profile.
 * The request body is the message content, exactly what would be put in queue01. The message
 * goes through the same {@link ProcessMessageUseCase} as a queued one, synchronously on the
 * request thread, and the response is its {@link ProcessingOutcome}: the Kafka event, or why it
 * was diverted to queue02.
 *
 * <p>Unlike the real consumer there is no concurrency cap and no redelivery: a failure that the
 * queue would redeliver is returned as 500, and the caller decides whether to send the message
 * again with a higher {@code attempt}.
 */
@JBossLog
@Path("/mock-queue/queue01/messages")
@IfBuildProfile(MockQueueProfile.NAME)
@RequiredArgsConstructor
public class MockQueueResource {

    public static final String MESSAGE_ID = "X-Message-Id";
    public static final String CORRELATION_ID = "X-Correlation-Id";

    private final ProcessMessageUseCase useCase;

    @POST
    @Consumes(MediaType.WILDCARD)
    @Produces(MediaType.APPLICATION_JSON)
    public Response send(String payload,
                         @HeaderParam(MESSAGE_ID) String messageId,
                         @HeaderParam(CORRELATION_ID) String correlationId,
                         @QueryParam("attempt") @DefaultValue("1") long attempt) {
        if (payload == null || payload.isBlank()) {
            return error(Response.Status.BAD_REQUEST, null, "The request body is the message content and must not be empty");
        }
        if (attempt < 1) {
            return error(Response.Status.BAD_REQUEST, null, "attempt must be >= 1");
        }
        String id = isBlank(messageId) ? UUID.randomUUID().toString() : messageId;
        // Same rule as the Azure consumer: without headers, the message id is the correlation id.
        String correlation = isBlank(correlationId) ? id : correlationId;
        MessageContext context = new MessageContext(id, correlation, attempt, OffsetDateTime.now(ZoneOffset.UTC), payload);

        try (var ignored = MessageLogContext.open(context)) {
            try {
                log.infof("[mock] Message received on queue01 (attempt %d)", attempt);
                ProcessingOutcome outcome = useCase.process(context);
                return Response.ok(outcome).header(MESSAGE_ID, id).header(CORRELATION_ID, correlation).build();
            } catch (RuntimeException e) {
                // Inside the MDC scope, so the error log keeps messageId and correlationId. The body
                // gets a fixed text: exception messages are for the log, not for HTTP callers.
                log.errorf(e, "[mock] Message processing failed; a real queue would redeliver it");
                return error(Response.Status.INTERNAL_SERVER_ERROR, id,
                        "Processing failed; a real queue would redeliver the message. See the log for details");
            }
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static Response error(Response.Status status, String messageId, String message) {
        return Response.status(status).entity(new MockQueueError(messageId, message)).build();
    }

    /** Error body; {@code messageId} is null when the request was rejected before processing. */
    public record MockQueueError(String messageId, String error) {
    }
}
