package pe.aravello.infrastructure.rest.auth;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AccessTokenCacheTest {

    private static final Instant START = Instant.parse("2026-12-22T10:00:00Z");

    @Mock
    AuthServerRestClient authServer;
    @Mock
    AuthServerProperties properties;

    private final MutableClock clock = new MutableClock(START);
    private AccessTokenCache cache;

    @BeforeEach
    void setUp() {
        lenient().when(properties.clientId()).thenReturn("client");
        lenient().when(properties.clientSecret()).thenReturn("secret");
        lenient().when(properties.scope()).thenReturn("scope");
        lenient().when(properties.refreshBeforeExpiry()).thenReturn(Duration.ofSeconds(60));
        lenient().when(properties.failureBackoff()).thenReturn(Duration.ofSeconds(5));
        cache = new AccessTokenCache(authServer, properties, clock);
    }

    @Test
    void firstRefreshFetchesAToken() {
        givenTokens("t1");

        cache.refreshIfDue();

        assertEquals("t1", cache.token());
        assertTrue(cache.hasUsableToken());
        assertEquals(Optional.of(START.plusSeconds(300)), cache.expiresAt());
        verify(authServer).requestToken("client_credentials", "client", "secret", "scope");
    }

    @Test
    void tokenIsServedFromCacheWithoutCallingTheAuthServer() {
        givenTokens("t1");
        cache.refreshIfDue();

        for (int i = 0; i < 100; i++) {
            assertEquals("t1", cache.token());
        }

        verify(authServer, times(1)).requestToken(anyString(), anyString(), anyString(), anyString());
    }

    @ParameterizedTest(name = "after {0}s: refreshed={1}")
    @CsvSource({
            "0, false",
            "239, false",   // 3:59 into a 5-minute token: not due yet
            "240, true",    // 4:00 = expiry - 60 s: due
            "299, true"
    })
    void refreshesOnlyWhenDue(long elapsedSeconds, boolean refreshed) {
        givenTokens("t1", "t2");
        cache.refreshIfDue();

        clock.advance(Duration.ofSeconds(elapsedSeconds));
        cache.refreshIfDue();

        assertEquals(refreshed ? "t2" : "t1", cache.token());
    }

    @Test
    void failedRefreshKeepsTheCurrentTokenUntilItExpires() {
        givenTokens("t1");
        cache.refreshIfDue();
        when(authServer.requestToken(anyString(), anyString(), anyString(), anyString())).thenThrow(new RuntimeException("auth down"));
        clock.advance(Duration.ofSeconds(250));

        assertThrows(RuntimeException.class, cache::refreshIfDue);

        assertEquals("t1", cache.token());
        assertTrue(cache.hasUsableToken());
    }

    @Test
    void expiredTokenIsFetchedOnTheRequestPath() {
        givenTokens("t1", "t2");
        cache.refreshIfDue();
        clock.advance(Duration.ofSeconds(300));

        assertFalse(cache.hasUsableToken());
        assertEquals("t2", cache.token());
    }

    @Test
    void noTokenAndAuthServerDownFailsTheRequest() {
        when(authServer.requestToken(anyString(), anyString(), anyString(), anyString())).thenThrow(new RuntimeException("auth down"));

        assertThrows(RuntimeException.class, cache::token);
        assertFalse(cache.hasUsableToken());
        assertEquals(Optional.empty(), cache.expiresAt());
    }

    @Test
    void marginLongerThanTheTokenIsCappedAtHalfItsLifetime() {
        when(properties.refreshBeforeExpiry()).thenReturn(Duration.ofMinutes(10));
        givenTokens("t1", "t2");
        cache.refreshIfDue();

        clock.advance(Duration.ofSeconds(149));
        cache.refreshIfDue();
        assertEquals("t1", cache.token());

        clock.advance(Duration.ofSeconds(1));
        cache.refreshIfDue();
        assertEquals("t2", cache.token());
    }

    @ParameterizedTest
    @CsvSource(value = {"NULL, 300", "'', 300", "' ', 300", "t1, 0", "t1, -1"}, nullValues = "NULL")
    void rejectsInvalidTokenResponses(String accessToken, long expiresIn) {
        when(authServer.requestToken(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new TokenResponse(accessToken, "Bearer", expiresIn));

        assertThrows(IllegalStateException.class, cache::refreshIfDue);
        assertFalse(cache.hasUsableToken());
    }

    @Test
    void rejectsAnEmptyResponse() {
        when(authServer.requestToken(anyString(), anyString(), anyString(), anyString())).thenReturn(null);

        assertThrows(IllegalStateException.class, cache::refreshIfDue);
    }

    @Test
    void concurrentCallersWithoutATokenShareOneAuthServerCall() throws Exception {
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(authServer.requestToken(anyString(), anyString(), anyString(), anyString())).thenAnswer(invocation -> {
            inFlight.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new TokenResponse("t1", "Bearer", 300);
        });
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(pool.submit(cache::token));
            }
            assertTrue(inFlight.await(5, TimeUnit.SECONDS));
            release.countDown();
            for (Future<String> result : results) {
                assertEquals("t1", result.get(5, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        verify(authServer, times(1)).requestToken(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void afterAFailureCallersFailFastUntilTheBackoffEnds() {
        when(authServer.requestToken(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new RuntimeException("auth down"))
                .thenReturn(new TokenResponse("t1", "Bearer", 300));

        assertThrows(RuntimeException.class, cache::token);
        clock.advance(Duration.ofSeconds(4));
        IllegalStateException fastFailure = assertThrows(IllegalStateException.class, cache::token);
        assertEquals("auth down", fastFailure.getCause().getMessage());
        verify(authServer, times(1)).requestToken(anyString(), anyString(), anyString(), anyString());

        clock.advance(Duration.ofSeconds(1));
        assertEquals("t1", cache.token());
        verify(authServer, times(2)).requestToken(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void successClearsTheBackoff() {
        when(authServer.requestToken(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new RuntimeException("auth down"))
                .thenReturn(new TokenResponse("t1", "Bearer", 300))
                .thenThrow(new RuntimeException("auth down again"))
                .thenReturn(new TokenResponse("t2", "Bearer", 300));
        assertThrows(RuntimeException.class, cache::token);
        clock.advance(Duration.ofSeconds(5));
        assertEquals("t1", cache.token());

        cache.invalidate("t1");
        assertThrows(RuntimeException.class, cache::token);
        clock.advance(Duration.ofSeconds(5));

        assertEquals("t2", cache.token());
    }

    @Test
    void invalidateDropsOnlyTheRejectedToken() {
        givenTokens("t1", "t2");
        cache.refreshIfDue();

        assertTrue(cache.invalidate("t1"));
        assertFalse(cache.hasUsableToken());
        assertEquals("t2", cache.token());

        // A late 401 for the old token must not drop the new one.
        assertFalse(cache.invalidate("t1"));
        assertEquals("t2", cache.token());
        verify(authServer, times(2)).requestToken(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void invalidateWithoutATokenDoesNothing() {
        assertFalse(cache.invalidate("t1"));
    }

    @Test
    void accessTokenNeverPrintsItsValue() {
        AccessToken token = new AccessToken("secret-token", START, START.plusSeconds(1));

        assertFalse(token.toString().contains("secret-token"));
    }

    @Test
    void refreshIfDueDoesNothingWhileTheTokenIsFresh() {
        givenTokens("t1");
        cache.refreshIfDue();

        cache.refreshIfDue();
        cache.refreshIfDue();

        verify(authServer, times(1)).requestToken(anyString(), anyString(), anyString(), anyString());
        verify(authServer, never()).requestToken("other", "client", "secret", "scope");
    }

    private void givenTokens(String first, String... next) {
        TokenResponse[] rest = new TokenResponse[next.length];
        for (int i = 0; i < next.length; i++) {
            rest[i] = new TokenResponse(next[i], "Bearer", 300);
        }
        when(authServer.requestToken(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new TokenResponse(first, "Bearer", 300), rest);
    }

    private static final class MutableClock extends Clock {

        private volatile Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
