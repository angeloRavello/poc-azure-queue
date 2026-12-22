package pe.aravello.infrastructure.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import pe.aravello.domain.exception.MessageProcessingException;
import pe.aravello.domain.model.ProcessingResult;

/**
 * Serializes the processing result the same way for every outbound channel.
 */
@ApplicationScoped
@RequiredArgsConstructor
public class OutboundPayloadSerializer {

    private final ObjectMapper objectMapper;

    public String toJson(ProcessingResult result) {
        try {
            return objectMapper.writeValueAsString(result);
        } catch (JsonProcessingException e) {
            throw new MessageProcessingException("Failed to serialize processing result", e);
        }
    }
}
