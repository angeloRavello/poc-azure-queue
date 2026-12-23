package pe.aravello.infrastructure.messaging.mock;

/**
 * Build profile that replaces Azure Storage Queue with an HTTP endpoint. With it active, the
 * queue01 consumer, its health checks and the queue02 publisher are not built, so the app never
 * connects to Azure. Combine it with other profiles, for example {@code local,mock-queue}.
 */
public final class MockQueueProfile {

    public static final String NAME = "mock-queue";

    private MockQueueProfile() {
    }
}
