package pe.aravello.infrastructure.rest.auth;

import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.interceptor.Interceptor;
import lombok.RequiredArgsConstructor;
import lombok.extern.jbosslog.JBossLog;

/**
 * Keeps {@link AccessTokenCache} fresh outside the message processing path.
 *
 * <p>The scheduler ticks every {@code app.rest.auth-server.refresh-check-interval} (15 s) and refreshes
 * only when the token is due, that is {@code refresh-before-expiry} (1 min) before it expires:
 * every 4 minutes for a 5-minute token. A fixed {@code every = "4m"} would do the same on the
 * happy path, but after a failed refresh it would wait another 4 minutes, past the expiry.
 * Ticking often retries within seconds and costs nothing when the token is still fresh.
 */
@JBossLog
@ApplicationScoped
@RequiredArgsConstructor
public class AccessTokenRefreshJob {

    private final AccessTokenCache cache;

    /**
     * Fetches the first token before the queue consumer starts, which observes the same event
     * with the default priority (later). A failure is not fatal: the scheduler retries.
     */
    void onStart(@Observes @Priority(Interceptor.Priority.APPLICATION) StartupEvent event) {
        refresh();
    }

    @Scheduled(identity = "access-token-refresh",
            every = "${app.rest.auth-server.refresh-check-interval}",
            delayed = "${app.rest.auth-server.refresh-check-interval}",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void refresh() {
        try {
            cache.refreshIfDue();
        } catch (RuntimeException e) {
            log.errorf(e, "Access token refresh failed; current token expires at %s",
                    cache.expiresAt().map(Object::toString).orElse("(none)"));
        }
    }
}
