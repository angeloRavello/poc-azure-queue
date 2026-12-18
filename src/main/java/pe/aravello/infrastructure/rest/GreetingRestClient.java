package pe.aravello.infrastructure.rest;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.rest.client.annotation.ClientHeaderParam;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

@RegisterRestClient(configKey = "greeting-api")
@Path("/api/v1/greetings")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@ClientHeaderParam(name = "X-Source-System", value = "${quarkus.application.name}")
public interface GreetingRestClient {

    /**
     * @return the raw JSON response body
     */
    @POST
    @Path("/{messageId}")
    String greet(@PathParam("messageId") String messageId,
                 @QueryParam("attempt") long attempt,
                 @HeaderParam("X-Correlation-Id") String correlationId,
                 String body);
}
