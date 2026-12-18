package pe.aravello.infrastructure.messaging.azure;

import com.azure.core.http.HttpClient;
import com.azure.core.http.rest.PagedIterable;
import com.azure.core.util.Context;
import com.azure.storage.queue.QueueClient;
import com.azure.storage.queue.QueueClientBuilder;
import com.azure.storage.queue.models.QueueMessageItem;
import com.azure.storage.queue.models.SendMessageResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedConstruction;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

@ExtendWith(MockitoExtension.class)
class AzureQueueClientTest {

    private static final String QUEUE_NAME = "queue01";
    private static final String CONNECTION_STRING = "UseDevelopmentStorage=true";
    private static final Duration VISIBILITY_TIMEOUT = Duration.ofSeconds(30);

    @Mock
    private QueueClient queueClient;

    @Mock
    private HttpClient httpClient;

    private MockedConstruction<QueueClientBuilder> builderConstruction;
    private AzureQueueClient client;

    @BeforeEach
    void setUp() {
        builderConstruction = mockConstruction(QueueClientBuilder.class,
                withSettings().defaultAnswer(RETURNS_SELF),
                (builder, context) -> when(builder.buildClient()).thenReturn(queueClient));

        client = new TestQueueClient(new TestProperties(QUEUE_NAME, CONNECTION_STRING), httpClient);
    }

    @AfterEach
    void tearDown() {
        builderConstruction.close();
    }

    @Test
    void constructorBuildsClientFromPropertiesAndSharedHttpClient() {
        assertEquals(1, builderConstruction.constructed().size());
        QueueClientBuilder builder = builderConstruction.constructed().getFirst();

        verify(builder).connectionString(CONNECTION_STRING);
        verify(builder).queueName(QUEUE_NAME);
        verify(builder).httpClient(httpClient);
        verify(builder).buildClient();
    }

    @Test
    void nameReturnsQueueNameFromAzureClient() {
        when(queueClient.getQueueName()).thenReturn(QUEUE_NAME);

        assertEquals(QUEUE_NAME, client.name());
    }

    @Test
    @SuppressWarnings("unchecked")
    void receiveReturnsReceivedMessagesUsingVisibilityTimeout() {
        QueueMessageItem first = message("id-1", "receipt-1");
        QueueMessageItem second = message("id-2", "receipt-2");
        PagedIterable<QueueMessageItem> page = mock(PagedIterable.class);
        when(page.stream()).thenReturn(Stream.of(first, second));
        when(queueClient.receiveMessages(2, VISIBILITY_TIMEOUT, null, Context.NONE)).thenReturn(page);

        List<QueueMessageItem> received = client.receive(2, VISIBILITY_TIMEOUT);

        assertEquals(List.of(first, second), received);
    }

    @Test
    @SuppressWarnings("unchecked")
    void receiveReturnsEmptyListWhenQueueIsEmpty() {
        PagedIterable<QueueMessageItem> page = mock(PagedIterable.class);
        when(page.stream()).thenReturn(Stream.empty());
        when(queueClient.receiveMessages(16, VISIBILITY_TIMEOUT, null, Context.NONE)).thenReturn(page);

        assertTrue(client.receive(16, VISIBILITY_TIMEOUT).isEmpty());
    }

    @Test
    void deleteUsesMessageIdAndPopReceipt() {
        client.delete(message("id-1", "receipt-1"));

        verify(queueClient).deleteMessage("id-1", "receipt-1");
    }

    @Test
    void sendPublishesPayloadAndReturnsNewMessageId() {
        SendMessageResult result = mock(SendMessageResult.class);
        when(result.getMessageId()).thenReturn("new-id");
        when(queueClient.sendMessage("{\"message\":\"hello world\"}")).thenReturn(result);

        String messageId = client.send("{\"message\":\"hello world\"}");

        assertSame("new-id", messageId);
    }

    private static QueueMessageItem message(String id, String popReceipt) {
        return new QueueMessageItem().setMessageId(id).setPopReceipt(popReceipt);
    }

    private record TestProperties(String name, String connectionString) implements AzureQueueProperties {
    }

    private static final class TestQueueClient extends AzureQueueClient {

        TestQueueClient(AzureQueueProperties properties, HttpClient httpClient) {
            super(properties, httpClient);
        }
    }
}
