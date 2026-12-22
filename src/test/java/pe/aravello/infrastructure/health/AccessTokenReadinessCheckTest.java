package pe.aravello.infrastructure.health;

import org.eclipse.microprofile.health.HealthCheckResponse;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import pe.aravello.infrastructure.rest.auth.AccessTokenCache;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AccessTokenReadinessCheckTest {

    @ParameterizedTest
    @CsvSource(value = {"true, 2026-12-22T10:05:00Z, UP", "false, NULL, DOWN"}, nullValues = "NULL")
    void readyOnlyWithAUsableToken(boolean usable, String expiresAt, HealthCheckResponse.Status expected) {
        AccessTokenCache cache = mock(AccessTokenCache.class);
        when(cache.hasUsableToken()).thenReturn(usable);
        when(cache.expiresAt()).thenReturn(Optional.ofNullable(expiresAt).map(Instant::parse));

        HealthCheckResponse response = new AccessTokenReadinessCheck(cache).call();

        assertEquals(AccessTokenReadinessCheck.NAME, response.getName());
        assertEquals(expected, response.getStatus());
        assertEquals(expiresAt == null ? "none" : expiresAt, response.getData().orElseThrow().get("expiresAt"));
    }
}
