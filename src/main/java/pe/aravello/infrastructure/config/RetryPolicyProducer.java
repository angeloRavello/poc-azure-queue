package pe.aravello.infrastructure.config;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import pe.aravello.application.service.RetryPolicy;

/** Exposes {@code worker.max-delivery-attempts} to the application layer without config types. */
@ApplicationScoped
public class RetryPolicyProducer {

    @Produces
    @Singleton
    RetryPolicy retryPolicy(WorkerConfig config) {
        return new RetryPolicy(config.maxDeliveryAttempts());
    }
}
