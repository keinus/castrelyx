package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.*;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class PriorityHuntTelemetryTest {
  @Test
  void rejectsUnboundedTimeAndDestinationBatchesBeforeQueryingStorage() {
    var reader = new PriorityHuntTelemetry(null);
    Instant until = Instant.parse("2026-01-02T00:00:00Z");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> reader.read(until, until, until, List.of("192.0.2.1")));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> reader.read(until.minusSeconds(32 * 86400L), until, until, List.of()));
    var tooMany = IntStream.range(0, 101).mapToObj(i -> "192.0.2." + i).toList();
    assertThatIllegalArgumentException()
        .isThrownBy(() -> reader.read(until.minusSeconds(60), until, until, tooMany));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> reader.read(until.minusSeconds(60), until, until, Collections.singletonList(null)));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> reader.read(until.minusSeconds(60), until, until, List.of("host.example")));
  }
}
