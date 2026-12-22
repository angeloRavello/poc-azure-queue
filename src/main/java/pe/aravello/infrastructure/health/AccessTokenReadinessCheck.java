package pe.aravello.infrastructure.health;

import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;
import pe.aravello.infrastructure.rest.auth.AccessTokenCache;

/**
 * Not ready while no usable API Procesor token is cached: every message would fail with 401.
 * Readiness only, never liveness: an auth server outage is not fixed by restarting the pod.
 */
@Readiness
@ApplicationScoped
@RequiredArgsConstructor
public class AccessTokenReadinessCheck implements HealthCheck {

    static final String NAME = "api-procesor-token";

    private final AccessTokenCache tokenCache;

    @Override
    public HealthCheckResponse call() {
        return HealthCheckResponse.named(NAME)
                .status(tokenCache.hasUsableToken())
                .withData("expiresAt", tokenCache.expiresAt().map(Object::toString).orElse("none"))
                .build();
    }
}
