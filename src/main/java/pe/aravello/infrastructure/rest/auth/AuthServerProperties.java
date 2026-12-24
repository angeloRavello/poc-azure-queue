package pe.aravello.infrastructure.rest.auth;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

import java.time.Duration;

/**
 * Client credentials for the auth server and the token refresh policy ({@code app.rest.auth-server.*}).
 * The auth server URL and timeouts live in {@code quarkus.rest-client.auth-server}.
 */
@ConfigMapping(prefix = "app.rest.auth-server")
public interface AuthServerProperties {

    String clientId();

    String clientSecret();

    /** Scope requested with the token, sent as the {@code scope} query parameter. */
    String scope();

    /**
     * How long before expiry the token is replaced. With a 5-minute token and the default of
     * 1 minute, a new token is fetched every 4 minutes.
     */
    @WithDefault("60s")
    Duration refreshBeforeExpiry();

    /**
     * After a failed token request, how long callers on the request path fail fast instead of
     * calling the auth server again. Keep it well below the visibility timeout.
     */
    @WithDefault("5s")
    Duration failureBackoff();

    /**
     * How often the scheduler checks whether the token is due. It bounds both the delay of a
     * scheduled refresh and the wait before retrying a failed one.
     */
    @WithDefault("15s")
    Duration refreshCheckInterval();
    // Read by the @Scheduled expression in AccessTokenRefreshJob; declared here so it is
    // validated and documented with the rest of auth-server.*.
}
