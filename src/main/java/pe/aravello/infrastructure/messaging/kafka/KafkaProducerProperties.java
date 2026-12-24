package pe.aravello.infrastructure.messaging.kafka;

import io.smallrye.config.ConfigMapping;

/**
 * Kafka producer settings ({@code app.kafka-producer.*}). Never move them to {@code kafka.}: SmallRye
 * Reactive Messaging reads that prefix as defaults for every Kafka channel once it is added.
 */
@ConfigMapping(prefix = "app.kafka-producer")
public interface KafkaProducerProperties {

    String topic();
}
