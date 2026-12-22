package pe.aravello.infrastructure.rest.apiprocesor;

import io.quarkiverse.openapi.generator.providers.ConfigCredentialsProvider;
import io.quarkiverse.openapi.generator.providers.CredentialsContext;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Alternative;
import lombok.RequiredArgsConstructor;
import pe.aravello.infrastructure.rest.auth.AccessTokenCache;

import java.util.Optional;

/**
 * Supplies the bearer token of the generated API Procesor client from {@link AccessTokenCache}.
 *
 * <p>The generated {@code CompositeAuthenticationProvider} filter asks the active
 * {@code CredentialsProvider} for a token on every request. The extension's default,
 * {@link ConfigCredentialsProvider}, is an alternative with priority 100 that reads static
 * values from configuration; this one has priority 200, so it wins. It overrides only the
 * bearer token of this spec and keeps the config-based behavior for everything else.
 */
@Dependent
@Alternative
@Priority(200)
@RequiredArgsConstructor
public class ApiProcesorCredentialsProvider extends ConfigCredentialsProvider {

    static final String SPEC_ID = "api_procesor_v1_yaml";
    static final String SECURITY_SCHEME = "bearerAuth";

    private final AccessTokenCache tokenCache;

    @Override
    public Optional<String> getBearerToken(CredentialsContext context) {
        if (SPEC_ID.equals(context.getOpenApiSpecId()) && SECURITY_SCHEME.equals(context.getAuthName())) {
            return Optional.of(tokenCache.token());
        }
        return super.getBearerToken(context);
    }
}
