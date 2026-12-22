package pe.aravello.infrastructure.rest.apiprocesor;

import io.quarkiverse.openapi.generator.providers.CredentialsContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import pe.aravello.infrastructure.rest.auth.AccessTokenCache;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ApiProcesorCredentialsProviderTest {

    @Mock
    AccessTokenCache tokenCache;
    @InjectMocks
    ApiProcesorCredentialsProvider provider;

    @Test
    void suppliesTheCachedTokenForTheApiProcesorBearerScheme() {
        when(tokenCache.token()).thenReturn("t1");
        CredentialsContext context = new CredentialsContext(null, "api_procesor_v1_yaml", "bearerAuth");

        assertEquals(Optional.of("t1"), provider.getBearerToken(context));
    }
}
