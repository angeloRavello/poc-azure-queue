package pe.aravello.infrastructure.messaging.azure.queue01;

import io.smallrye.config.ConfigMapping;
import pe.aravello.infrastructure.messaging.azure.AzureQueueProperties;

@ConfigMapping(prefix = "app.azure.storage.queues.queue01")
public interface Queue01Properties extends AzureQueueProperties {
}
