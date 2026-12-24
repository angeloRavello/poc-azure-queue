package pe.aravello.infrastructure.config;

import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import pe.aravello.application.service.RetryPolicy;

/** Exposes {@code app.worker.max-delivery-attempts} to the application layer without config types. */
@ApplicationScoped
public class RetryPolicyProducer {

    // @Startup builds it at boot, so an invalid app.worker.max-delivery-attempts stops the app at
    // startup instead of failing every message.
    @Produces
    @Startup
    @Singleton
    RetryPolicy retryPolicy(WorkerConfig config) {
        return new RetryPolicy(config.maxDeliveryAttempts());
    }
}
