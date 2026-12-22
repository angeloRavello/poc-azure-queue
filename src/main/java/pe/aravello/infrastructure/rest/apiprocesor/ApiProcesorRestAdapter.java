package pe.aravello.infrastructure.rest.apiprocesor;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.jbosslog.JBossLog;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import pe.aravello.application.port.out.ProcessorGateway;
import pe.aravello.domain.exception.MessageProcessingException;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;
import pe.aravello.infrastructure.rest.apiprocesor.generated.api.ProcessesApi;
import pe.aravello.infrastructure.rest.apiprocesor.generated.model.ProcessRequest;
import pe.aravello.infrastructure.rest.apiprocesor.generated.model.ProcessResponse;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Calls API Procesor through the client generated from {@code openapi/api-procesor-v1.yaml} and
 * maps between domain and generated types, so the application layer never sees the latter.
 *
 * <p>Where each header comes from:
 * <ul>
 *   <li>{@code Authorization}: {@link ApiProcesorCredentialsProvider}, from the shared token cache.</li>
 *   <li>{@code X-Correlation-Id}: the inbound message, stable across retries.</li>
 *   <li>{@code X-Channel-Id}: the {@code api-procesor.channel-id} property, the same on every call.</li>
 *   <li>{@code X-Request-Id}: a new UUID per call, so the provider can tell retries apart.</li>
 *   <li>{@code X-Source-System}: not in the contract; added by configuration in
 *       {@code quarkus.rest-client.api-procesor.headers}.</li>
 * </ul>
 */
@JBossLog
@ApplicationScoped
public class ApiProcesorRestAdapter implements ProcessorGateway {

    private final ProcessesApi api;
    private final ApiProcesorProperties properties;
    private final Supplier<UUID> requestIdGenerator;

    // Hand-written constructor: Lombok does not copy @RestClient to generated constructors.
    @Inject
    public ApiProcesorRestAdapter(@RestClient ProcessesApi api, ApiProcesorProperties properties) {
        this(api, properties, UUID::randomUUID);
    }

    ApiProcesorRestAdapter(ProcessesApi api, ApiProcesorProperties properties, Supplier<UUID> requestIdGenerator) {
        this.api = api;
        this.properties = properties;
        this.requestIdGenerator = requestIdGenerator;
    }

    @Override
    public ProcessingResult process(MessageContext context) {
        UUID requestId = requestIdGenerator.get();
        ProcessRequest request = new ProcessRequest()
                .payload(context.payload())
                .enqueuedAt(context.enqueuedAt());
        try {
            ProcessResponse response = api.createProcess(
                    context.messageId(),
                    context.attempt(),
                    context.correlationId(),
                    properties.channelId(),
                    requestId,
                    request);
            log.debugf("API Procesor responded with status %s (requestId=%s)", response.getStatus(), requestId);
            return toResult(response);
        } catch (RuntimeException e) {
            throw new MessageProcessingException("API Procesor call failed (requestId=" + requestId + ")", e);
        }
    }

    private static ProcessingResult toResult(ProcessResponse response) {
        if (response == null || response.getStatus() == null) {
            throw new IllegalStateException("API Procesor returned no status");
        }
        return new ProcessingResult(response.getProcessId(), response.getStatus().value(), response.getMessage());
    }
}
