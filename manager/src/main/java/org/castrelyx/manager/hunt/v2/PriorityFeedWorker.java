package org.castrelyx.manager.hunt.v2;

import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class PriorityFeedWorker {
  private static final Logger LOG = LoggerFactory.getLogger(PriorityFeedWorker.class);
  private final PriorityHuntIntel intel;
  private final PriorityFeedState state;
  private final Clock clock;
  private final ExecutorService tasks = Executors.newThreadPerTaskExecutor(
      Thread.ofVirtual().name("priority-feed-", 0).factory());
  private final AtomicBoolean checking = new AtomicBoolean();

  PriorityFeedWorker(PriorityHuntIntel intel, PriorityFeedState state, Clock clock) {
    this.intel = intel;
    this.state = state;
    this.clock = clock;
  }

  @Scheduled(fixedDelayString = "${manager.hunt.feed-check-interval-ms:60000}",
      initialDelayString = "${manager.hunt.feed-initial-delay-ms:1000}")
  public void tick() {
    if (!intel.configured() || !checking.compareAndSet(false, true)) return;
    Instant at = clock.instant();
    try {
      tasks.execute(() -> check(at));
    } catch (RejectedExecutionException shuttingDown) {
      checking.set(false);
    }
  }

  private void check(Instant at) {
    try {
      String source = intel.sourceKey();
      var claim = state.claim(source, at);
      // Only the holder of the durable 15-minute poll slot contacts the supplier. A slow
      // request must leave both the outage check and the ordinary hunt free to run.
      if (claim != null) tasks.execute(() -> receive(claim, at));
      state.checkStaleness(source, at);
    } catch (RuntimeException failure) {
      LOG.warn("Public feed health check failed ({})", failure.getClass().getSimpleName());
    } finally {
      checking.set(false);
    }
  }

  private void receive(PriorityFeedState.Claim claim, Instant at) {
    PriorityHuntIntel.Refresh result;
    try {
      result = intel.refresh(at, claim.etag(), claim.lastModified(), claim.hasSnapshot());
    } catch (RuntimeException failure) {
      LOG.warn("Public feed refresh failed ({})", failure.getClass().getSimpleName());
      result = PriorityHuntIntel.Refresh.failed("STIX 피드를 갱신하지 못했습니다.");
    }
    try {
      state.finish(claim, clock.instant(), result);
    } catch (RuntimeException failure) {
      LOG.warn("Public feed result could not be saved ({})", failure.getClass().getSimpleName());
    }
  }

  @PreDestroy void stop() {
    tasks.shutdownNow();
  }
}
