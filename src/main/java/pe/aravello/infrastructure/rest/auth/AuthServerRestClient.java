package pe.aravello.infrastructure.rest.auth;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

@RegisterRestClient(configKey = "auth-server")
@Path("/oauth2/token")
public interface AuthServerRestClient {

    String CLIENT_CREDENTIALS = "client_credentials";

    @POST
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.APPLICATION_JSON)
    TokenResponse requestToken(@FormParam("grant_type") String grantType,
                               @FormParam("client_id") String clientId,
                               @FormParam("client_secret") String clientSecret);
}
