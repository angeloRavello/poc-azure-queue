package pe.aravello.infrastructure.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import pe.aravello.domain.exception.MessageProcessingException;

/**
 * Serializes the processing result the same way for every outbound channel.
 */
@ApplicationScoped
@RequiredArgsConstructor
public class OutboundPayloadSerializer {

    private final ObjectMapper objectMapper;

    public String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new MessageProcessingException("Failed to serialize outbound payload", e);
        }
    }
}
