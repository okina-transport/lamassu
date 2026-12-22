package org.entur.lamassu.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import org.entur.lamassu.config.v3.GlobalFeedConfiguration;
import org.entur.lamassu.mapper.entitymapper.SystemDiscoveryMapper;
import org.entur.lamassu.model.discovery.System;
import org.entur.lamassu.model.provider.FeedProvider;
import org.entur.lamassu.service.FeedProviderService;
import org.entur.lamassu.service.idmapping.IdMappingService;
import org.junit.jupiter.api.Test;
import org.mobilitydata.gbfs.v3_0.manifest.GBFSVersion;

class SystemDiscoveryServiceImplTest {

  private final SystemDiscoveryMapper mapper = mock(SystemDiscoveryMapper.class);

  @Test
  void v2DiscoveryHidesV3ProvidersWithoutRemovingThem() {
    var v2Provider = provider("v2", "2.3");
    var v3Provider = provider("v3", "3.0");
    var providers = new ArrayList<>(List.of(v2Provider, v3Provider));

    var discovery = service(providers)
      .getSystemDiscovery(GBFSVersion.Version._2_3, false);

    assertEquals(1, discovery.getSystems().size());
    verify(mapper, never())
      .mapSystemDiscovery(eq(v3Provider), any(), anyBoolean(), anyBoolean());
    assertEquals(List.of(v2Provider, v3Provider), providers);
  }

  @Test
  void v2DiscoveryKeepsProvidersWithoutVersion() {
    var providers = new ArrayList<>(List.of(provider("unversioned", null)));

    var discovery = service(providers)
      .getSystemDiscovery(GBFSVersion.Version._2_3, false);

    assertEquals(1, discovery.getSystems().size());
  }

  private SystemDiscoveryServiceImpl service(List<FeedProvider> providers) {
    var feedProviderService = mock(FeedProviderService.class);
    when(feedProviderService.getFeedProviders()).thenReturn(providers);
    when(mapper.mapSystemDiscovery(any(), any(), anyBoolean(), anyBoolean()))
      .thenReturn(new System());
    return new SystemDiscoveryServiceImpl(
      feedProviderService,
      mapper,
      mock(GlobalFeedConfiguration.class),
      "http://localhost",
      false,
      mock(IdMappingService.class)
    );
  }

  private static FeedProvider provider(String systemId, String version) {
    var provider = new FeedProvider();
    provider.setSystemId(systemId);
    provider.setVersion(version);
    return provider;
  }
}
