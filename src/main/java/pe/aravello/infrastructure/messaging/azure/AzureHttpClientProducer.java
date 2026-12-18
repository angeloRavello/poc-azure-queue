package pe.aravello.infrastructure.messaging.azure;

import com.azure.core.http.HttpClient;
import com.azure.core.http.jdk.httpclient.JdkHttpClientBuilder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

/**
 * Single HTTP client shared by every queue client. Uses the JDK HTTP client so the Azure SDK
 * does not bring its own Netty.
 */
@ApplicationScoped
public class AzureHttpClientProducer {

    @Produces
    @Singleton
    HttpClient azureHttpClient() {
        return new JdkHttpClientBuilder().build();
    }
}
