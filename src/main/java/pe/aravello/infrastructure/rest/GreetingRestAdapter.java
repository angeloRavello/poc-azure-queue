package pe.aravello.infrastructure.rest;

import jakarta.enterprise.context.ApplicationScoped;
import lombok.extern.jbosslog.JBossLog;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import pe.aravello.application.port.out.GreetingGateway;
import pe.aravello.domain.exception.MessageProcessingException;
import pe.aravello.domain.model.MessageContext;

@JBossLog
@ApplicationScoped
public class GreetingRestAdapter implements GreetingGateway {

    private final GreetingRestClient client;

    // Hand-written constructor: Lombok does not copy @RestClient to generated constructors.
    public GreetingRestAdapter(@RestClient GreetingRestClient client) {
        this.client = client;
    }

    @Override
    public String greet(MessageContext context) {
        try {
            String response = client.greet(context.messageId(), context.attempt(), context.correlationId(), context.payload());
            log.debugf("Greeting service responded: %s", response);
            return response;
        } catch (RuntimeException e) {
            throw new MessageProcessingException("Greeting service call failed", e);
        }
    }
}
