package org.entur.lamassu.integration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.entur.lamassu.config.KafkaConfig;
import org.entur.lamassu.model.monitoring.InputSubscriptionData;
import org.entur.lamassu.model.monitoring.SubscriptionMonitoring;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.test.utils.KafkaTestUtils;

class SubscriptionMonitoringIntegrationTest extends AbstractIntegrationTestBase {

  private static final Gson GSON = new Gson();
  private static final Duration POLL_TIMEOUT = Duration.ofSeconds(15);

  @Autowired
  private KafkaConfig kafkaConfig;

  @Test
  void testSubscriptionMonitoringDataSentToKafka() {
    // When executing this test, GBFS subscriptions are created based on configured feed providers.
    // It queries provider URLs and shall send subscription monitoring data to KAFKA.
    // Act - nothing to act, messages are sent asynchronously to KAFKA by the subscriptions
    List<SubscriptionMonitoring> monitorings = pollUntil(
      kafkaConfig.getSubscriptionMonitoringTopic(),
      SubscriptionMonitoring.class,
      sms ->
        sms.stream().anyMatch(sm -> "TESTATLANTIS".equals(sm.getDataset())) &&
        sms.stream().anyMatch(sm -> "TESTOZON".equals(sm.getDataset()))
    );

    // Assert
    assertFalse(
      monitorings.isEmpty(),
      "should retrieve subscription monitoring data from KAFKA"
    );
    assertTrue(
      monitorings
        .stream()
        .anyMatch(sm ->
          "TESTATLANTIS".equals(sm.getDataset()) &&
          "GBFS".equals(sm.getDataType()) &&
          "200".equals(sm.getHttpStatus()) &&
          "http://localhost:8888/testatlantis/gbfs".equals(sm.getProducerUrl())
        ),
      "shall contain ATLANTIS subscription monitoring data"
    );
    assertTrue(
      monitorings
        .stream()
        .anyMatch(sm ->
          "TESTOZON".equals(sm.getDataset()) &&
          "GBFS".equals(sm.getDataType()) &&
          "200".equals(sm.getHttpStatus()) &&
          "http://localhost:8888/testozon/gbfs".equals(sm.getProducerUrl())
        ),
      "shall contain OZON subscription monitoring data"
    );
  }

  @Test
  void testSubscriptionInputDataSentToKafka() {
    // When executing this test, GBFS subscriptions are created based on configured feed providers.
    // It queries provider URLs and shall send subscription monitoring data to KAFKA.
    // Act - nothing to act, messages are sent asynchronously to KAFKA by the subscriptions
    List<InputSubscriptionData> isds = pollUntil(
      kafkaConfig.getSubscriptionDataTopic(),
      InputSubscriptionData.class,
      list ->
        list.stream().anyMatch(isd -> "TESTATLANTIS".equals(isd.getDataset())) &&
        list.stream().anyMatch(isd -> "TESTOZON".equals(isd.getDataset()))
    );

    // Assert
    assertFalse(isds.isEmpty(), "should retrieve subscription input data from KAFKA");
    assertTrue(
      isds
        .stream()
        .anyMatch(sm ->
          "TESTATLANTIS".equals(sm.getDataset()) &&
          "GBFS".equals(sm.getDataType()) &&
          2L == sm.getNbElements()
        ),
      "shall contain ATLANTIS subscription input data"
    );
    assertTrue(
      isds
        .stream()
        .anyMatch(sm ->
          "TESTOZON".equals(sm.getDataset()) &&
          "GBFS".equals(sm.getDataType()) &&
          2L == sm.getNbElements()
        ),
      "shall contain OZON subscription input data"
    );
  }

  /**
   * Reads the topic until the expected messages are received or the timeout expires. The messages
   * are sent asynchronously (see KafkaSendExecutor): a single poll may return before they arrive.
   */
  private <T> List<T> pollUntil(
    String topic,
    Class<T> type,
    Predicate<List<T>> expectedReceived
  ) {
    List<T> received = new ArrayList<>();
    try (
      KafkaConsumer<String, String> consumer = new KafkaConsumer<>(
        KafkaTestUtils.consumerProps(broker.getBrokersAsString(), "test-" + topic)
      )
    ) {
      consumer.subscribe(Collections.singleton(topic));
      long deadline = System.currentTimeMillis() + POLL_TIMEOUT.toMillis();
      while (!expectedReceived.test(received) && System.currentTimeMillis() < deadline) {
        consumer
          .poll(Duration.ofMillis(500))
          .forEach(r -> received.add(GSON.fromJson(r.value(), type)));
      }
    }
    return received;
  }
}
