package pe.aravello.infrastructure.messaging.azure.queue02;

import io.smallrye.config.ConfigMapping;
import pe.aravello.infrastructure.messaging.azure.AzureQueueProperties;

@ConfigMapping(prefix = "app.azure.storage.queues.queue02")
public interface Queue02Properties extends AzureQueueProperties {
}
