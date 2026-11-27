package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class PriorityFeedWorkerTest {
  @Test void healthChecksContinueWhileTheSupplierIsStillResponding() throws Exception {
    var at = Instant.parse("2026-11-22T08:00:00Z");
    var intel = mock(PriorityHuntIntel.class);
    var state = mock(PriorityFeedState.class);
    var claim = new PriorityFeedState.Claim("source", "lease", "\"v1\"", null, true);
    var unchanged = new PriorityHuntIntel.Refresh(true, true, null, "\"v1\"", null, "");
    when(intel.configured()).thenReturn(true);
    when(intel.sourceKey()).thenReturn("source");
    when(state.claim("source", at)).thenReturn(claim).thenReturn(null);
    var contacted = new CountDownLatch(1);
    var respond = new CountDownLatch(1);
    when(intel.refresh(at, "\"v1\"", null, true)).thenAnswer(call -> {
      contacted.countDown();
      if (!respond.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("provider still blocked");
      return unchanged;
    });
    var worker = new PriorityFeedWorker(intel, state, Clock.fixed(at, ZoneOffset.UTC));
    try {
      worker.tick();
      assertThat(contacted.await(3, TimeUnit.SECONDS)).isTrue();
      await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
        worker.tick();
        verify(state, atLeast(2)).checkStaleness("source", at);
      });
      verify(state, never()).finish(any(), any(), any());
      respond.countDown();
      verify(state, timeout(3000)).finish(claim, at, unchanged);
      verify(intel).refresh(at, "\"v1\"", null, true);
    } finally {
      respond.countDown();
      worker.stop();
    }
  }
}
