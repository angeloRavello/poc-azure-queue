package pe.aravello.application.port.out;

import pe.aravello.domain.model.MessageContext;

public interface GreetingGateway {

    /**
     * Calls the external greeting service for the given message.
     *
     * @return the JSON response body, unmodified
     */
    String greet(MessageContext context);
}
