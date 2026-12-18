package pe.aravello.infrastructure.messaging.azure;

/**
 * Properties every Azure Storage Queue needs. Each queue declares its own
 * {@code @ConfigMapping} interface extending this one, with its own prefix.
 */
public interface AzureQueueProperties {

    String name();

    String connectionString();
}
