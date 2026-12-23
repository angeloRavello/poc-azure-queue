package pe.aravello.infrastructure.rest.auth;

import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

/**
 * Token endpoint of the auth server. Its contract takes every value as a query parameter and
 * no body. The client secret therefore travels in the URL: never enable REST client request
 * logging for {@code auth-server}, since it would write the secret to the logs.
 */
@RegisterRestClient(configKey = "auth-server")
@Path("/oauth2/token")
public interface AuthServerRestClient {

    String CLIENT_CREDENTIALS = "client_credentials";

    @POST
    @Produces(MediaType.APPLICATION_JSON)
    TokenResponse requestToken(@QueryParam("grant_type") String grantType,
                               @QueryParam("client_id") String clientId,
                               @QueryParam("client_secret") String clientSecret,
                               @QueryParam("scope") String scope);
}
