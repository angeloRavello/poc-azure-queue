package pe.aravello.infrastructure.messaging.azure.queue02;

import com.azure.core.http.HttpClient;
import jakarta.inject.Singleton;
import pe.aravello.infrastructure.messaging.azure.AzureQueueClient;

/** Outbound queue the processing result is published to. */
@Singleton
public class Queue02Client extends AzureQueueClient {

    public Queue02Client(Queue02Properties properties, HttpClient httpClient) {
        super(properties, httpClient);
    }
}
