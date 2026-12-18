package pe.aravello.infrastructure.messaging.azure;

import com.azure.core.http.HttpClient;
import com.azure.core.util.Context;
import com.azure.storage.queue.QueueClient;
import com.azure.storage.queue.QueueClientBuilder;
import com.azure.storage.queue.models.QueueMessageItem;

import java.time.Duration;
import java.util.List;

/**
 * Base client for one Azure Storage Queue. Each queue gets its own subclass bean, so injection
 * points are typed by queue and need no CDI qualifiers.
 *
 * <p>Subclasses must be {@code @Singleton} (not {@code @ApplicationScoped}): this class has no
 * no-args constructor, so it cannot be wrapped in a client proxy.
 */
public abstract class AzureQueueClient {

    private final QueueClient client;

    protected AzureQueueClient(AzureQueueProperties properties, HttpClient httpClient) {
        this.client = new QueueClientBuilder()
                .connectionString(properties.connectionString())
                .queueName(properties.name())
                .httpClient(httpClient)
                .buildClient();
    }

    public String name() {
        return client.getQueueName();
    }

    public List<QueueMessageItem> receive(int maxMessages, Duration visibilityTimeout) {
        return client.receiveMessages(maxMessages, visibilityTimeout, null, Context.NONE)
                .stream()
                .toList();
    }

    public void delete(QueueMessageItem message) {
        client.deleteMessage(message.getMessageId(), message.getPopReceipt());
    }

    /** @return the id assigned to the new message */
    public String send(String payload) {
        return client.sendMessage(payload).getMessageId();
    }
}
