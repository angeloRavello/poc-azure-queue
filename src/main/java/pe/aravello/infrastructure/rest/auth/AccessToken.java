package pe.aravello.infrastructure.rest.auth;

import java.time.Instant;

/**
 * A bearer token with the instants that drive its lifecycle.
 *
 * @param value     raw token, without the {@code Bearer } prefix
 * @param refreshAt when the scheduler should replace it
 * @param expiresAt when the auth server stops accepting it
 */
record AccessToken(String value, Instant refreshAt, Instant expiresAt) {

    boolean isUsableAt(Instant now) {
        return now.isBefore(expiresAt);
    }

    boolean isDueAt(Instant now) {
        return !now.isBefore(refreshAt);
    }

    @Override
    public String toString() {
        // Never log the token itself.
        return "AccessToken[refreshAt=" + refreshAt + ", expiresAt=" + expiresAt + "]";
    }
}
