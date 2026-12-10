package org.entur.lamassu.config;

import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.kafka.DefaultKafkaProducerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Protects the application against an unavailable KAFKA broker.
 * <p>
 * When the broker is down, {@code KafkaTemplate.send} blocks the calling thread for up to
 * {@code max.block.ms} (KAFKA default: 60s) then throws. The callers are the threads fetching
 * the GBFS feeds: they all end up blocked (or killed by the exception) and the feeds are no
 * longer updated.
 * <p>
 * So the send blocking time is reduced, and the messages are sent from a dedicated bounded pool
 * (see {@link org.entur.lamassu.service.KafkaSendExecutor}).
 */
@Configuration
public class KafkaProducerConfig {

  /**
   * Limits the time a send may block when the broker is unavailable (KAFKA default: 60s).
   */
  @Bean
  public DefaultKafkaProducerFactoryCustomizer maxBlockMsProducerFactoryCustomizer(
    @Value("${fr.okina.lamassu.kafka.maxBlockMs:2000}") int maxBlockMs
  ) {
    return producerFactory ->
      producerFactory.updateConfigs(
        Map.of(ProducerConfig.MAX_BLOCK_MS_CONFIG, maxBlockMs)
      );
  }
}
