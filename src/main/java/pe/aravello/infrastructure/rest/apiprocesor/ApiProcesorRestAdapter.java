package pe.aravello.infrastructure.rest.apiprocesor;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import lombok.extern.jbosslog.JBossLog;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import pe.aravello.application.port.out.ProcessorGateway;
import pe.aravello.domain.exception.MessageProcessingException;
import pe.aravello.domain.model.CustomerRecord;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;
import pe.aravello.infrastructure.rest.apiprocesor.generated.api.ProcessesApi;
import pe.aravello.infrastructure.rest.apiprocesor.generated.model.ProcessRequest;
import pe.aravello.infrastructure.rest.apiprocesor.generated.model.ProcessResponse;
import pe.aravello.infrastructure.rest.auth.AccessTokenCache;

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
 *   <li>{@code X-Channel-Id}: the {@code app.rest.api-procesor.channel-id} property, the same on every call.</li>
 *   <li>{@code X-Request-Id}: a new UUID per call, so the provider can tell retries apart.</li>
 *   <li>{@code X-Source-System}: not in the contract; added by configuration in
 *       {@code quarkus.rest-client.api-procesor.headers}.</li>
 * </ul>
 *
 * <p>A 401 means the API rejected the token before its expiry (revoked, keys rotated). The
 * adapter drops that token and retries once with a new one, in the same delivery attempt:
 * without this, every message would fail until the scheduled refresh and could use up its
 * attempts and end in queue02.
 */
@JBossLog
@ApplicationScoped
public class ApiProcesorRestAdapter implements ProcessorGateway {

    private final ProcessesApi api;
    private final ApiProcesorProperties properties;
    private final AccessTokenCache tokenCache;
    private final Supplier<UUID> requestIdGenerator;

    // Hand-written constructor: Lombok does not copy @RestClient to generated constructors.
    @Inject
    public ApiProcesorRestAdapter(@RestClient ProcessesApi api, ApiProcesorProperties properties,
                                  AccessTokenCache tokenCache) {
        this(api, properties, tokenCache, UUID::randomUUID);
    }

    ApiProcesorRestAdapter(ProcessesApi api, ApiProcesorProperties properties, AccessTokenCache tokenCache,
                           Supplier<UUID> requestIdGenerator) {
        this.api = api;
        this.properties = properties;
        this.tokenCache = tokenCache;
        this.requestIdGenerator = requestIdGenerator;
    }

    @Override
    public ProcessingResult process(MessageContext context, CustomerRecord record) {
        ProcessRequest request = new ProcessRequest()
                .customerId(record.customerId())
                .documentNumber(record.documentNumber())
                .cardNumber(record.cardNumber())
                .enqueuedAt(context.enqueuedAt());
        return call(context, request, true);
    }

    private ProcessingResult call(MessageContext context, ProcessRequest request, boolean retryOnUnauthorized) {
        UUID requestId = requestIdGenerator.get();
        try {
            // The credentials provider reads this same cached value for the Authorization header.
            String token = tokenCache.token();
            // 4xx/5xx never reach the try body: the default exception mapper throws
            // WebApplicationException even though the method returns Response.
            try (Response response = api.createProcess(
                    context.messageId(),
                    context.attempt(),
                    context.correlationId(),
                    properties.channelId(),
                    requestId,
                    request)) {
                ProcessingResult result = toResult(response.readEntity(ProcessResponse.class));
                log.debugf("API Procesor responded %d with status %s (requestId=%s)",
                        response.getStatus(), result.status(), requestId);
                return result;
            } catch (WebApplicationException e) {
                if (!isUnauthorized(e)) {
                    throw e;
                }
                tokenCache.invalidate(token);
                if (!retryOnUnauthorized) {
                    throw e;
                }
                log.warnf("API Procesor rejected the access token (requestId=%s), retrying once with a new one", requestId);
            }
        } catch (RuntimeException e) {
            throw new MessageProcessingException("API Procesor call failed (requestId=" + requestId + ")", e);
        }
        return call(context, request, false);
    }

    private static boolean isUnauthorized(WebApplicationException e) {
        return e.getResponse() != null && e.getResponse().getStatus() == Response.Status.UNAUTHORIZED.getStatusCode();
    }

    private static ProcessingResult toResult(ProcessResponse response) {
        if (response == null || response.getStatus() == null) {
            throw new IllegalStateException("API Procesor returned no status");
        }
        return new ProcessingResult(response.getProcessId(), response.getStatus().value(), response.getMessage());
    }
}
