package pe.aravello.infrastructure.rest.auth;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.jbosslog.JBossLog;
import org.eclipse.microprofile.rest.client.inject.RestClient;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Holds the one bearer token shared by every worker thread of the pod.
 *
 * <p>{@link AccessTokenRefreshJob} keeps it fresh in the background, so {@link #token()} is a
 * volatile read on the hot path and never waits for the auth server. Only when no usable token
 * exists (the auth server was down for longer than the refresh margin) does a caller fetch one
 * synchronously; the lock makes the other callers wait for that single request instead of each
 * sending its own.
 */
@JBossLog
@ApplicationScoped
public class AccessTokenCache {

    private final AuthServerRestClient authServer;
    private final AuthServerProperties properties;
    private final Clock clock;
    private final ReentrantLock refreshLock = new ReentrantLock();

    private volatile AccessToken current;

    // Hand-written constructor: Lombok does not copy @RestClient to generated constructors.
    @Inject
    public AccessTokenCache(@RestClient AuthServerRestClient authServer, AuthServerProperties properties) {
        this(authServer, properties, Clock.systemUTC());
    }

    AccessTokenCache(AuthServerRestClient authServer, AuthServerProperties properties, Clock clock) {
        this.authServer = authServer;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Returns a usable token, fetching one only if none is cached or the cached one expired.
     *
     * @throws RuntimeException if a token is needed and the auth server call fails
     */
    public String token() {
        AccessToken token = current;
        if (token != null && token.isUsableAt(clock.instant())) {
            return token.value();
        }
        log.warn("No usable access token cached, fetching one on the request path");
        return refresh(false).value();
    }

    /**
     * Replaces the token if it is missing or due. Called by the scheduler; a failure keeps the
     * current token, which stays usable until it expires.
     */
    public void refreshIfDue() {
        AccessToken token = current;
        if (token == null || token.isDueAt(clock.instant())) {
            refresh(true);
        }
    }

    /**
     * @return whether a token that the auth server still accepts is cached
     */
    public boolean hasUsableToken() {
        AccessToken token = current;
        return token != null && token.isUsableAt(clock.instant());
    }

    /**
     * @return when the cached token expires, if there is one
     */
    public Optional<Instant> expiresAt() {
        return Optional.ofNullable(current).map(AccessToken::expiresAt);
    }

    private AccessToken refresh(boolean onlyIfDue) {
        refreshLock.lock();
        try {
            // Another thread may have refreshed while this one waited for the lock.
            AccessToken token = current;
            Instant now = clock.instant();
            boolean fresh = token != null && (onlyIfDue ? !token.isDueAt(now) : token.isUsableAt(now));
            if (fresh) {
                return token;
            }
            AccessToken fetched = fetch();
            current = fetched;
            log.debugf("Access token refreshed: %s", fetched);
            return fetched;
        } finally {
            refreshLock.unlock();
        }
    }

    private AccessToken fetch() {
        TokenResponse response = authServer.requestToken(
                AuthServerRestClient.CLIENT_CREDENTIALS, properties.clientId(), properties.clientSecret());
        if (response == null || response.accessToken() == null || response.accessToken().isBlank()) {
            throw new IllegalStateException("Auth server returned no access token");
        }
        if (response.expiresIn() <= 0) {
            throw new IllegalStateException("Auth server returned a non-positive expires_in: " + response.expiresIn());
        }
        Instant now = clock.instant();
        Duration lifetime = Duration.ofSeconds(response.expiresIn());
        Instant expiresAt = now.plus(lifetime);
        // A margin as long as the token itself would refresh on every tick: keep at least half the lifetime.
        Duration margin = properties.refreshBeforeExpiry().compareTo(lifetime.dividedBy(2)) > 0
                ? lifetime.dividedBy(2)
                : properties.refreshBeforeExpiry();
        return new AccessToken(response.accessToken(), expiresAt.minus(margin), expiresAt);
    }
}
