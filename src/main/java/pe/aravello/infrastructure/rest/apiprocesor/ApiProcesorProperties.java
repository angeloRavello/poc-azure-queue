package pe.aravello.infrastructure.rest.apiprocesor;

import io.smallrye.config.ConfigMapping;

/**
 * Values the API Procesor contract requires on every call ({@code api-procesor.*}). The URL and
 * timeouts live in {@code quarkus.rest-client.api-procesor}.
 */
@ConfigMapping(prefix = "api-procesor")
public interface ApiProcesorProperties {

    /**
     * Sent as the {@code X-Channel-Id} header, the same value on every request.
     */
    String channelId();
}
