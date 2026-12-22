package pe.aravello.infrastructure.messaging.kafka;

import io.smallrye.config.ConfigMapping;

/**
 * Kafka producer settings ({@code kafka-producer.*}). The prefix is not {@code kafka.}: SmallRye
 * Reactive Messaging reads that prefix as defaults for every Kafka channel once it is added.
 */
@ConfigMapping(prefix = "kafka-producer")
public interface KafkaProducerProperties {

    String topic();
}
