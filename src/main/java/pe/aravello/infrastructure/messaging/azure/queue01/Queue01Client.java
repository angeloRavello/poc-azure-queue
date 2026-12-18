package pe.aravello.infrastructure.messaging.azure.queue01;

import com.azure.core.http.HttpClient;
import jakarta.inject.Singleton;
import pe.aravello.infrastructure.messaging.azure.AzureQueueClient;

/** Inbound queue consumed by the worker. */
@Singleton
public class Queue01Client extends AzureQueueClient {

    public Queue01Client(Queue01Properties properties, HttpClient httpClient) {
        super(properties, httpClient);
    }
}
