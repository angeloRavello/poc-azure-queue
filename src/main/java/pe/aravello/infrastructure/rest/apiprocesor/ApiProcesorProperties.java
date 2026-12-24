package pe.aravello.infrastructure.rest.apiprocesor;

import io.smallrye.config.ConfigMapping;

/**
 * Values the API Procesor contract requires on every call ({@code app.rest.api-procesor.*}). The
 * URL and timeouts live in {@code quarkus.rest-client.api-procesor}.
 */
@ConfigMapping(prefix = "app.rest.api-procesor")
public interface ApiProcesorProperties {

    /** Header values that come from configuration, the same on every request. */
    Headers headers();

    interface Headers {

        /** Sent as the {@code X-Channel-Id} header. */
        String channelId();

        /** Sent as the {@code X-Source-System} header. */
        String sourceSystem();
    }
}
