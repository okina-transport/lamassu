package org.entur.lamassu.service;

import com.google.gson.Gson;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.entur.lamassu.config.KafkaConfig;
import org.entur.lamassu.metrics.MetricsService;
import org.entur.lamassu.model.monitoring.InputSubscriptionData;
import org.entur.lamassu.model.monitoring.SubscriptionMonitoring;
import org.entur.lamassu.model.provider.FeedProvider;
import org.jetbrains.annotations.Nullable;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.support.GenericMessage;
import org.springframework.stereotype.Service;

/**
 * Sends subscription monitoring data to KAFKA.
 * <p>
 * The messages are sent asynchronously from a bounded pool (see {@link KafkaSendExecutor}), and
 * discarded when this pool is full, so that an unavailable broker never blocks nor kills the
 * threads fetching the GBFS feeds.
 */
@Service
@Slf4j
public class SubscriptionMonitoringService {

  private static final Gson GSON = new Gson();
  private static final long DISCARD_LOG_INTERVAL_MS = 60_000;

  private final KafkaConfig kafkaConfig;
  private final KafkaTemplate<Integer, String> template;
  private final KafkaSendExecutor kafkaSendExecutor;
  private final MetricsService metricsService;
  private final AtomicLong discardedSinceLastLog = new AtomicLong();
  private final AtomicLong lastDiscardLogTime = new AtomicLong();

  public SubscriptionMonitoringService(
    KafkaConfig kafkaConfig,
    KafkaTemplate<Integer, String> template,
    KafkaSendExecutor kafkaSendExecutor,
    MetricsService metricsService
  ) {
    this.kafkaConfig = kafkaConfig;
    this.template = template;
    this.kafkaSendExecutor = kafkaSendExecutor;
    this.metricsService = metricsService;
  }

  public void sendSubscriptionMonitoringData(
    @Nullable Integer httpStatus,
    FeedProvider fp,
    URI producerUrl
  ) {
    if (!kafkaConfig.isKafkaEnabled()) {
      return;
    }
    SubscriptionMonitoring sm = new SubscriptionMonitoring();
    sm.setDataset(fp.getSystemId().toUpperCase());
    sm.setHttpStatus(httpStatus == null ? "" : httpStatus.toString());
    sm.setProducerUrl(producerUrl.toString());
    log.debug("Send subscription monitoring data to KAFKA: {}", sm);
    send(kafkaConfig.getSubscriptionMonitoringTopic(), GSON.toJson(sm));
  }

  public void sendSubscriptionInputData(FeedProvider fp, int nbStations) {
    if (!kafkaConfig.isKafkaEnabled()) {
      return;
    }
    InputSubscriptionData isd = new InputSubscriptionData();
    isd.setDataset(fp.getSystemId().toUpperCase());
    isd.setNbElements(nbStations);
    log.debug("Send input subscription data to KAFKA: {}", isd);
    send(kafkaConfig.getSubscriptionDataTopic(), GSON.toJson(isd));
  }

  private void send(String topic, String payload) {
    Map<String, Object> headers = new HashMap<>();
    headers.put(KafkaHeaders.TOPIC, topic);
    headers.put(
      KafkaConfig.KAFKA_HEADERS_ENV,
      kafkaConfig.getEnvironment().getBytes(StandardCharsets.UTF_8)
    );
    headers.put(
      KafkaConfig.KAFKA_HEADERS_CLIENT,
      kafkaConfig.getClientName().getBytes(StandardCharsets.UTF_8)
    );
    GenericMessage<String> message = new GenericMessage<>(payload, headers);
    if (!kafkaSendExecutor.execute(() -> doSend(topic, message))) {
      onDiscarded(topic);
    }
  }

  private void doSend(String topic, GenericMessage<String> message) {
    try {
      template.send(message);
    } catch (RuntimeException e) {
      log.warn("Failed to send message to KAFKA topic '{}': {}", topic, e.getMessage());
    }
  }

  private void onDiscarded(String topic) {
    metricsService.registerKafkaMessageDiscarded(topic);
    long discarded = discardedSinceLastLog.incrementAndGet();
    long now = System.currentTimeMillis();
    long last = lastDiscardLogTime.get();
    if (
      now - last >= DISCARD_LOG_INTERVAL_MS && lastDiscardLogTime.compareAndSet(last, now)
    ) {
      discardedSinceLastLog.addAndGet(-discarded);
      log.warn(
        "KAFKA send pool is full (broker down or too slow?): {} message(s) discarded since last warning",
        discarded
      );
    }
  }
}
