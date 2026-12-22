package org.entur.lamassu.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.entur.lamassu.cache.GBFSV2FeedCache;
import org.entur.lamassu.cache.GBFSV3FeedCache;
import org.entur.lamassu.client.ishtar.IshtarClient;
import org.entur.lamassu.config.feedprovider.FeedProviderConfigFile;
import org.entur.lamassu.leader.FeedUpdater;
import org.entur.lamassu.mapper.entitymapper.TranslationMapper;
import org.entur.lamassu.model.provider.FeedProvider;
import org.entur.lamassu.model.provider.GbfsModality;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FeedProviderServiceImplTest {

  private final FeedUpdater feedUpdater = mock(FeedUpdater.class);
  private final IshtarClient ishtarClient = mock(IshtarClient.class);
  private final GBFSV2FeedCache v2FeedCache = mock(GBFSV2FeedCache.class);
  private final GBFSV3FeedCache v3FeedCache = mock(GBFSV3FeedCache.class);
  private final FeedProvider existing = provider(GbfsModality.CYCLE_RENTAL);
  private FeedProviderServiceImpl service;

  @BeforeEach
  void setUp() {
    var config = new FeedProviderConfigFile();
    config.setProviders(new ArrayList<>(List.of(existing)));
    service =
      new FeedProviderServiceImpl(
        config,
        mock(TranslationMapper.class),
        feedUpdater,
        ishtarClient,
        v2FeedCache,
        v3FeedCache
      );
  }

  @Test
  void refreshWithoutChangeKeepsCachesSubscriptionsAndProducerCallDates() {
    Instant lastSuccess = Instant.parse("2026-12-22T10:00:00Z");
    Instant lastFailure = Instant.parse("2026-12-22T09:00:00Z");
    existing.setLastSuccessfulProducerCall(lastSuccess);
    existing.setLastFailedProducerCall(lastFailure);
    when(ishtarClient.fetchGbfsProviders())
      .thenReturn(List.of(provider(GbfsModality.CYCLE_RENTAL)));

    service.refreshFeedProviders();

    verify(feedUpdater, never()).stop();
    verify(feedUpdater, never()).start();
    verify(v2FeedCache, never()).clear(any());
    verify(v3FeedCache, never()).clear(any());
    assertEquals(lastSuccess, existing.getLastSuccessfulProducerCall());
    assertEquals(lastFailure, existing.getLastFailedProducerCall());
  }

  @Test
  void modalityChangeIsAppliedOnlyOnce() {
    when(ishtarClient.fetchGbfsProviders())
      .thenReturn(List.of(provider(GbfsModality.PARKING)));

    service.refreshFeedProviders();
    service.refreshFeedProviders();

    assertEquals(GbfsModality.PARKING, existing.getGbfsModality());
    verify(feedUpdater, times(1)).stop();
    verify(feedUpdater, times(1)).start();
    verify(v2FeedCache, times(1)).clear(any());
    verify(v3FeedCache, times(1)).clear(any());
  }

  private static FeedProvider provider(GbfsModality modality) {
    var provider = new FeedProvider();
    provider.setSystemId("freebike");
    provider.setCodespace("TST");
    provider.setUrl("https://example.com/gbfs.json");
    provider.setLanguage("fr");
    provider.setVersion("3.0");
    provider.setGbfsModality(modality);
    return provider;
  }
}
