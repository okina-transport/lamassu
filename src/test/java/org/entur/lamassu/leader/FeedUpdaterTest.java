package org.entur.lamassu.leader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import org.entur.gbfs.validation.model.ValidationResult;
import org.entur.lamassu.config.feedprovider.FeedProviderConfig;
import org.entur.lamassu.leader.entityupdater.EntityCachesUpdater;
import org.entur.lamassu.leader.entityupdater.StartupCleaner;
import org.entur.lamassu.leader.feedcachesupdater.V2FeedCachesUpdater;
import org.entur.lamassu.leader.feedcachesupdater.V3FeedCachesUpdater;
import org.entur.lamassu.mapper.feedmapper.v2.GbfsV2DeliveryMapper;
import org.entur.lamassu.mapper.feedmapper.v3.GbfsV3DeliveryMapper;
import org.entur.lamassu.metrics.MetricsService;
import org.entur.lamassu.model.provider.FeedProvider;
import org.entur.lamassu.service.SubscriptionMonitoringService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RBucket;
import org.redisson.api.RListMultimap;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.jms.support.converter.MessageConverter;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class FeedUpdaterTest {

  @Mock
  private FeedProviderConfig feedProviderConfig;

  @Mock
  private GbfsV2DeliveryMapper gbfsV2DeliveryMapper;

  @Mock
  private GbfsV3DeliveryMapper gbfsV3DeliveryMapper;

  @Mock
  private V2FeedCachesUpdater v2FeedCachesUpdater;

  @Mock
  private V3FeedCachesUpdater v3FeedCachesUpdater;

  @Mock
  private EntityCachesUpdater entityCachesUpdater;

  @Mock
  private RListMultimap<String, ValidationResult> validationResultsCache;

  @Mock
  private RBucket<Boolean> cacheReady;

  @Mock
  private MetricsService metricsService;

  @Mock
  private StartupCleaner startupCleaner;

  @Mock
  private RegisterIncomingDataEventHandler registerIncomingDataEventHandler;

  @Mock
  private JmsTemplate jmsTemplate;

  @Mock
  private MessageConverter messageConverter;

  @Mock
  private SubscriptionMonitoringService subscriptionMonitoringService;

  @InjectMocks
  private FeedUpdater feedUpdater;

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(
      feedUpdater,
      "subscriptionSetupMaxRetryDelaySeconds",
      3600L
    );
  }

  @AfterEach
  void tearDown() {
    feedUpdater.stop();
  }

  /**
   * Starts the feed updaters and waits for the initial subscription attempts to complete.
   */
  private void startAndWait() {
    feedUpdater.start();
    ForkJoinPool pool = currentPool();
    pool.awaitQuiescence(10, TimeUnit.SECONDS);
  }

  private ForkJoinPool currentPool() {
    Object run = ReflectionTestUtils.getField(feedUpdater, "currentRun");
    return (ForkJoinPool) ReflectionTestUtils.invokeMethod(run, "pool");
  }

  private FeedProvider unavailableFeed() {
    FeedProvider feedProvider = new FeedProvider();
    feedProvider.setSystemId("test_unavailable");
    feedProvider.setUrl("file:///non/existing/gbfs.json");
    feedProvider.setLanguage("fr");
    feedProvider.setVersion("3.0");
    return feedProvider;
  }

  @Test
  void setupBackoffIsKeptWhenFeedUpdatersAreRestarted() {
    when(feedProviderConfig.getProviders()).thenReturn(List.of(unavailableFeed()));

    // first attempt fails: next attempt scheduled in 60 seconds
    startAndWait();
    verify(metricsService, times(1)).registerSubscriptionSetup(any(), eq(false));

    // providers reloaded (e.g. from Ishtar): no immediate new attempt
    feedUpdater.stop();
    startAndWait();
    verify(metricsService, times(1)).registerSubscriptionSetup(any(), eq(false));
  }

  @Test
  void attemptOfAPreviousRunIsDropped() {
    FeedProvider feedProvider = unavailableFeed();
    when(feedProviderConfig.getProviders()).thenReturn(List.of());
    startAndWait();
    Object previousRun = ReflectionTestUtils.getField(feedUpdater, "currentRun");

    // restart, then an attempt (e.g. a pending retry) of the previous run is executed
    feedUpdater.stop();
    startAndWait();
    ReflectionTestUtils.invokeMethod(
      feedUpdater,
      "createSubscription",
      feedProvider,
      previousRun
    );

    verify(metricsService, never()).registerSubscriptionSetup(any(), anyBoolean());
  }

  @Test
  void setupBackoffIsResetWhenUrlChanges() {
    FeedProvider feedProvider = unavailableFeed();
    when(feedProviderConfig.getProviders()).thenReturn(List.of(feedProvider));

    startAndWait();
    feedProvider.setUrl("file:///other/non/existing/gbfs.json");

    // url changed: immediate new attempt
    feedUpdater.stop();
    startAndWait();
    verify(metricsService, times(2)).registerSubscriptionSetup(any(), eq(false));
  }

  @Test
  void retryDelayDoublesAfterEachFailure() {
    assertEquals(60, feedUpdater.computeRetryDelaySeconds(1));
    assertEquals(120, feedUpdater.computeRetryDelaySeconds(2));
    assertEquals(240, feedUpdater.computeRetryDelaySeconds(3));
    assertEquals(480, feedUpdater.computeRetryDelaySeconds(4));
    assertEquals(960, feedUpdater.computeRetryDelaySeconds(5));
    assertEquals(1920, feedUpdater.computeRetryDelaySeconds(6));
  }

  @Test
  void retryDelayIsCapped() {
    assertEquals(3600, feedUpdater.computeRetryDelaySeconds(7));
    assertEquals(3600, feedUpdater.computeRetryDelaySeconds(1000));
  }
}
