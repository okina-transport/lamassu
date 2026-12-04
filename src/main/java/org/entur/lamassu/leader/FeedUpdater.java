/*
 *
 *
 *  * Licensed under the EUPL, Version 1.2 or – as soon they will be approved by
 *  * the European Commission - subsequent versions of the EUPL (the "Licence");
 *  * You may not use this work except in compliance with the Licence.
 *  * You may obtain a copy of the Licence at:
 *  *
 *  *   https://joinup.ec.europa.eu/software/page/eupl
 *  *
 *  * Unless required by applicable law or agreed to in writing, software
 *  * distributed under the Licence is distributed on an "AS IS" basis,
 *  * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  * See the Licence for the specific language governing permissions and
 *  * limitations under the Licence.
 *
 */

package org.entur.lamassu.leader;

import jakarta.jms.Message;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.commons.collections4.CollectionUtils;
import org.entur.gbfs.GbfsSubscriptionManager;
import org.entur.gbfs.GbfsSubscriptionOptions;
import org.entur.gbfs.loader.v2.GbfsV2Delivery;
import org.entur.gbfs.loader.v3.GbfsV3Delivery;
import org.entur.gbfs.validation.model.ValidationResult;
import org.entur.lamassu.config.feedprovider.FeedProviderConfig;
import org.entur.lamassu.leader.entityupdater.EntityCachesUpdater;
import org.entur.lamassu.leader.entityupdater.StartupCleaner;
import org.entur.lamassu.leader.feedcachesupdater.V2FeedCachesUpdater;
import org.entur.lamassu.leader.feedcachesupdater.V3FeedCachesUpdater;
import org.entur.lamassu.mapper.feedmapper.GbfsFeedVersionMappers;
import org.entur.lamassu.mapper.feedmapper.v2.GbfsV2DeliveryMapper;
import org.entur.lamassu.mapper.feedmapper.v3.GbfsV3DeliveryMapper;
import org.entur.lamassu.metrics.MetricsService;
import org.entur.lamassu.model.provider.FeedProvider;
import org.entur.lamassu.service.SubscriptionMonitoringService;
import org.redisson.api.RBucket;
import org.redisson.api.RList;
import org.redisson.api.RListMultimap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jms.JmsException;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.jms.support.converter.MessageConverter;
import org.springframework.stereotype.Component;

/**
 * This class subscribes to all GBFS feeds and dispatches updates to feed cache updaters
 * and entity updaters
 */
@Component
@Profile("leader")
public class FeedUpdater {

  private static final String GBFS_TO_SIRI_QUEUE = "gbfs.to.siri";

  private static final int NUM_CORES = Runtime.getRuntime().availableProcessors();
  private static final long SUBSCRIPTION_SETUP_RETRY_DELAY_SECONDS = 60;
  private static final int MAX_BACKOFF_EXPONENT = 30;
  private final Logger logger = LoggerFactory.getLogger(this.getClass());
  private final FeedProviderConfig feedProviderConfig;
  private final GbfsV2DeliveryMapper gbfsV2DeliveryMapper;
  private final GbfsV3DeliveryMapper gbfsV3DeliveryMapper;
  private final V2FeedCachesUpdater v2FeedCachesUpdater;
  private final V3FeedCachesUpdater v3FeedCachesUpdater;
  private final EntityCachesUpdater entityCachesUpdater;
  private final RBucket<Boolean> cacheReady;
  /**
   * Thread pool and subscription manager of the current run of the feed updaters. A new one is
   * created on each (re)start: tasks of a previous run (pending retries, attempts in progress)
   * are bound to their own run and are dropped once it is no longer the current one.
   */
  private volatile UpdaterRun currentRun;

  private record UpdaterRun(
    ForkJoinPool pool,
    GbfsSubscriptionManager subscriptionManager
  ) {}

  private final RListMultimap<String, ValidationResult> validationResultsCache;
  private final StartupCleaner startupCleaner;
  private final RegisterIncomingDataEventHandler registerIncomingDataEventHandler;
  private final JmsTemplate jmsTemplate;
  private final MessageConverter messageConverter;
  private final SubscriptionMonitoringService subscriptionMonitoringService;

  @Value("${org.entur.lamassu.enableValidation:false}")
  private boolean enableValidation;

  @Value("${fr.okina.lamassu.enableGbfsV3ToV2Mapping:false}")
  private boolean enableGbfsV3ToV2Mapping;

  @Value("${org.entur.lamassu.maxValidationResultsPerSystem:10}")
  private Integer maxValidationResultsPerSystem;

  @Value("${org.entur.lamassu.subscriptionSetupMaxRetryDelaySeconds:3600}")
  private long subscriptionSetupMaxRetryDelaySeconds;

  private final MetricsService metricsService;
  private long iterationNb = 0;

  /**
   * Consecutive subscription setup failures, by systemId. Kept across restarts of the feed
   * updaters, so that the retry backoff is not reset when providers are reloaded.
   */
  private final Map<String, SetupFailure> setupFailures = new ConcurrentHashMap<>();

  private record SetupFailure(String url, int failedAttempts, Instant nextAttempt) {}

  @Autowired
  public FeedUpdater(
    FeedProviderConfig feedProviderConfig,
    GbfsV2DeliveryMapper gbfsV2DeliveryMapper,
    GbfsV3DeliveryMapper gbfsV3DeliveryMapper,
    V2FeedCachesUpdater v2FeedCachesUpdater,
    V3FeedCachesUpdater v3FeedCachesUpdater,
    EntityCachesUpdater entityCachesUpdater,
    RListMultimap<String, ValidationResult> validationResultsCache,
    RBucket<Boolean> cacheReady,
    MetricsService metricsService,
    StartupCleaner startupCleaner,
    RegisterIncomingDataEventHandler registerIncomingDataEventHandler,
    JmsTemplate jmsTemplate,
    MessageConverter messageConverter,
    SubscriptionMonitoringService subscriptionMonitoringService
  ) {
    this.feedProviderConfig = feedProviderConfig;
    this.gbfsV2DeliveryMapper = gbfsV2DeliveryMapper;
    this.gbfsV3DeliveryMapper = gbfsV3DeliveryMapper;
    this.v2FeedCachesUpdater = v2FeedCachesUpdater;
    this.v3FeedCachesUpdater = v3FeedCachesUpdater;
    this.entityCachesUpdater = entityCachesUpdater;
    this.validationResultsCache = validationResultsCache;
    this.cacheReady = cacheReady;
    this.metricsService = metricsService;
    this.startupCleaner = startupCleaner;
    this.registerIncomingDataEventHandler = registerIncomingDataEventHandler;
    this.jmsTemplate = jmsTemplate;
    this.messageConverter = messageConverter;
    this.subscriptionMonitoringService = subscriptionMonitoringService;
  }

  public void start() {
    startupCleaner.cleanup();
    var pool = new ForkJoinPool(
      NUM_CORES * 2,
      ForkJoinPool.defaultForkJoinWorkerThreadFactory,
      (thread, exception) -> logger.warn("Caught exception in ForkJoinPool", exception),
      true
    );
    var run = new UpdaterRun(pool, new GbfsSubscriptionManager(pool));
    currentRun = run;
    pool.execute(() -> createSubscriptions(run));
  }

  public void update() {
    var run = currentRun;
    if (run != null) {
      run.subscriptionManager().update();
    }
  }

  public void stop() {
    var run = currentRun;
    if (run != null) {
      run.pool().shutdown();
    }
  }

  public void createSubscriptions() {
    createSubscriptions(currentRun);
  }

  private void createSubscriptions(UpdaterRun run) {
    if (run != currentRun) {
      return;
    }
    var providers = feedProviderConfig.getProviders();
    // forget failures of feeds which are no longer configured
    Set<String> systemIds = providers
      .stream()
      .map(FeedProvider::getSystemId)
      .collect(Collectors.toSet());
    setupFailures.keySet().retainAll(systemIds);
    providers
      .parallelStream()
      .forEach(feedProvider -> createOrPostponeSubscription(feedProvider, run));
  }

  /**
   * Sets up the subscription of a feed, unless a previous setup failure of this feed requires
   * to wait: the backoff is kept when feed updaters are restarted (e.g. after providers are
   * refreshed from Ishtar).
   */
  private void createOrPostponeSubscription(FeedProvider feedProvider, UpdaterRun run) {
    SetupFailure failure = getSetupFailure(feedProvider);
    long remainingSeconds = failure == null
      ? 0
      : Duration.between(Instant.now(), failure.nextAttempt()).toSeconds();
    if (remainingSeconds > 0) {
      logger.info(
        "Subscription setup postponed ({} consecutive failure(s)), next attempt in {} seconds - systemId={}",
        failure.failedAttempts(),
        remainingSeconds,
        feedProvider.getSystemId()
      );
      scheduleSubscriptionSetup(feedProvider, remainingSeconds, run);
    } else {
      createSubscription(feedProvider, run);
    }
  }

  /**
   * Tries to set up the subscription of a feed. On failure, a new attempt is scheduled with an
   * exponential backoff (1 min, 2 min, 4 min...) capped by subscriptionSetupMaxRetryDelaySeconds.
   * The number of failed attempts is tracked per feed (systemId + url), so healthy feeds are not
   * impacted. It survives restarts of the feed updaters, and is reset once the subscription is
   * set up or when the url of the feed changes.
   * Once set up, failures on feed updates are handled by the backoff of the gbfs loader itself.
   *
   * @param feedProvider the feed to subscribe to
   */
  public void createSubscription(FeedProvider feedProvider) {
    createSubscription(feedProvider, currentRun);
  }

  private void createSubscription(FeedProvider feedProvider, UpdaterRun run) {
    if (run != currentRun) {
      // feed updaters restarted since this attempt was scheduled: the new run handles the feed
      return;
    }
    var options = new GbfsSubscriptionOptions(
      URI.create(feedProvider.getUrl()),
      feedProvider.getLanguage(),
      null,
      null,
      feedProvider.getAuthentication() != null
        ? feedProvider.getAuthentication().getRequestAuthenticator()
        : null,
      null,
      enableValidation,
      registerIncomingDataEventHandler
    );

    var interceptor = new LoggingSubscriptionUpdateInterceptor(feedProvider);

    String id;

    if (feedProvider.getVersion() != null && feedProvider.getVersion().startsWith("3")) {
      id =
        run
          .subscriptionManager()
          .subscribeV3(
            options,
            gbfsV3Delivery -> {
              registerV3Validation(feedProvider, gbfsV3Delivery);
              if (this.enableGbfsV3ToV2Mapping) {
                receiveV2Update(
                  feedProvider,
                  GbfsFeedVersionMappers.map(gbfsV3Delivery, feedProvider.getLanguage())
                );
              }
              receiveV3Update(feedProvider, gbfsV3Delivery);
              int nbStations = 0;
              if (
                gbfsV3Delivery.stationStatus() != null &&
                gbfsV3Delivery.stationStatus().getData() != null &&
                CollectionUtils.isNotEmpty(
                  gbfsV3Delivery.stationStatus().getData().getStations()
                )
              ) {
                nbStations =
                  gbfsV3Delivery.stationStatus().getData().getStations().size();
              }
              subscriptionMonitoringService.sendSubscriptionInputData(
                feedProvider,
                nbStations
              );
              cacheReady.set(true);
            },
            interceptor
          );
    } else {
      id =
        run
          .subscriptionManager()
          .subscribeV2(
            options,
            gbfsV2Delivery -> {
              registerV2Validation(feedProvider, gbfsV2Delivery);
              receiveV2Update(feedProvider, gbfsV2Delivery);
              receiveV3Update(
                feedProvider,
                GbfsFeedVersionMappers.map(gbfsV2Delivery, feedProvider.getLanguage())
              );
              int nbStations = 0;
              if (
                gbfsV2Delivery.stationStatus() != null &&
                gbfsV2Delivery.stationStatus().getData() != null &&
                CollectionUtils.isNotEmpty(
                  gbfsV2Delivery.stationStatus().getData().getStations()
                )
              ) {
                nbStations =
                  gbfsV2Delivery.stationStatus().getData().getStations().size();
              }
              subscriptionMonitoringService.sendSubscriptionInputData(
                feedProvider,
                nbStations
              );
              cacheReady.set(true);
            },
            interceptor
          );
    }

    if (run != currentRun) {
      // feed updaters restarted during this attempt: its result is discarded, the new run
      // handles the feed (a subscription created here belongs to the discarded manager)
      return;
    }

    SetupFailure previousFailure = getSetupFailure(feedProvider);
    int failedAttempts = previousFailure == null ? 0 : previousFailure.failedAttempts();

    if (id == null) {
      int attempts = failedAttempts + 1;
      long retryDelaySeconds = computeRetryDelaySeconds(attempts);
      setupFailures.put(
        feedProvider.getSystemId(),
        new SetupFailure(
          feedProvider.getUrl(),
          attempts,
          Instant.now().plusSeconds(retryDelaySeconds)
        )
      );
      logger.warn(
        "Failed to setup subscription ({} consecutive failure(s)), trying again in {} seconds - systemId={}",
        attempts,
        retryDelaySeconds,
        feedProvider.getSystemId()
      );
      metricsService.registerSubscriptionSetup(feedProvider, false);
      scheduleSubscriptionSetup(feedProvider, retryDelaySeconds, run);
    } else {
      setupFailures.remove(feedProvider.getSystemId());
      if (failedAttempts > 0) {
        logger.info(
          "Setup subscription complete after {} failed attempt(s) systemId={}",
          failedAttempts,
          feedProvider.getSystemId()
        );
      } else {
        logger.info(
          "Setup subscription complete systemId={}",
          feedProvider.getSystemId()
        );
      }
      metricsService.registerSubscriptionSetup(feedProvider, true);
      // after registration, immediately update the feed
      run.subscriptionManager().update(id);
    }
  }

  /**
   * Schedules a new setup attempt bound to the given run: if feed updaters are restarted in the
   * meantime, the attempt is dropped (the new run schedules its own attempt), so retry loops of
   * successive runs never pile up for the same feed.
   */
  private void scheduleSubscriptionSetup(
    FeedProvider feedProvider,
    long delaySeconds,
    UpdaterRun run
  ) {
    CompletableFuture
      .delayedExecutor(delaySeconds, TimeUnit.SECONDS)
      .execute(() -> {
        if (run == currentRun && !run.pool().isShutdown()) {
          run.pool().execute(() -> createSubscription(feedProvider, run));
        }
      });
  }

  /**
   * @return the last setup failure of the feed, or null if none or if its url has changed since
   */
  private SetupFailure getSetupFailure(FeedProvider feedProvider) {
    SetupFailure failure = setupFailures.get(feedProvider.getSystemId());
    return failure != null && Objects.equals(failure.url(), feedProvider.getUrl())
      ? failure
      : null;
  }

  /**
   * @param failedAttempts number of consecutive failed attempts (>= 1)
   * @return the delay before the next attempt: base delay * 2^(failedAttempts - 1), capped
   */
  long computeRetryDelaySeconds(int failedAttempts) {
    int exponent = Math.min(Math.max(failedAttempts - 1, 0), MAX_BACKOFF_EXPONENT);
    long delay = SUBSCRIPTION_SETUP_RETRY_DELAY_SECONDS << exponent;
    return Math.min(
      delay,
      Math.max(
        subscriptionSetupMaxRetryDelaySeconds,
        SUBSCRIPTION_SETUP_RETRY_DELAY_SECONDS
      )
    );
  }

  private void registerV2Validation(
    FeedProvider feedProvider,
    GbfsV2Delivery gbfsV2Delivery
  ) {
    if (enableValidation) {
      if (gbfsV2Delivery.validationResult().summary().errorsCount() > 0) {
        logger.info(
          "Validation errors in feed update for system {}",
          feedProvider.getSystemId()
        );
      }
      updateValidationReportsCache(
        feedProvider.getSystemId(),
        gbfsV2Delivery.validationResult()
      );
      metricsService.registerValidationResult(
        feedProvider,
        gbfsV2Delivery.validationResult()
      );
    }
  }

  private void registerV3Validation(
    FeedProvider feedProvider,
    GbfsV3Delivery gbfsV3Delivery
  ) {
    if (enableValidation) {
      if (gbfsV3Delivery.validationResult().summary().errorsCount() > 0) {
        logger.info(
          "Validation errors in feed update for system {}",
          feedProvider.getSystemId()
        );
      }
      updateValidationReportsCache(
        feedProvider.getSystemId(),
        gbfsV3Delivery.validationResult()
      );
      metricsService.registerValidationResult(
        feedProvider,
        gbfsV3Delivery.validationResult()
      );
    }
  }

  private void updateValidationReportsCache(
    String systemId,
    ValidationResult validationResult
  ) {
    RList<ValidationResult> validationResults = validationResultsCache.get(systemId);
    var mostRecent = CollectionUtils.isEmpty(validationResults)
      ? null
      : validationResults.getLast();

    if (validationResult.sameAs(mostRecent)) {
      validationResults.fastSet(validationResults.size() - 1, validationResult);
    } else {
      validationResults.add(validationResult);

      // Configurable maximum history?
      if (validationResults.size() > maxValidationResultsPerSystem) {
        validationResults.removeFirst();
      }
    }
  }

  private void receiveV2Update(FeedProvider feedProvider, GbfsV2Delivery gbfsV2Delivery) {
    var mappedDelivery = gbfsV2DeliveryMapper.mapGbfsDelivery(
      gbfsV2Delivery,
      feedProvider
    );
    LocalDateTime start = LocalDateTime.now();
    v2FeedCachesUpdater.updateFeedCaches(feedProvider, mappedDelivery);
    LocalDateTime end = LocalDateTime.now();
    double duration = ChronoUnit.MILLIS.between(start, end) * 0.001;
    logger.debug(
      "GBFS data recovery time : {} iteration {} : {}s",
      feedProvider.getSystemId(),
      iterationNb,
      duration
    );
    iterationNb++;
  }

  private void receiveV3Update(FeedProvider feedProvider, GbfsV3Delivery gbfsV3Delivery) {
    if (gbfsV3Delivery.stationStatus() != null) {
      try {
        jmsTemplate.send(
          GBFS_TO_SIRI_QUEUE,
          session -> {
            Message m = messageConverter.toMessage(
              gbfsV3Delivery.stationStatus(),
              session
            );
            m.setStringProperty("systemId", feedProvider.getSystemId().toUpperCase());
            return m;
          }
        );
      } catch (JmsException e) {
        logger.error("Error sending GBFS v3 delivery to broker", e);
      }
    }
    var mappedDelivery = gbfsV3DeliveryMapper.mapGbfsDelivery(
      gbfsV3Delivery,
      feedProvider
    );
    LocalDateTime start = LocalDateTime.now();
    var oldDelivery = v3FeedCachesUpdater.updateFeedCaches(feedProvider, mappedDelivery);
    if (Boolean.TRUE.equals(feedProvider.getAggregate())) {
      entityCachesUpdater.updateEntityCaches(feedProvider, mappedDelivery, oldDelivery);
    }
    LocalDateTime end = LocalDateTime.now();
    double duration = ChronoUnit.MILLIS.between(start, end) * 0.001;
    logger.debug(
      "GBFS data recovery time : {} iteration {} : {}s",
      feedProvider.getSystemId(),
      iterationNb,
      duration
    );
    iterationNb++;
  }
}
