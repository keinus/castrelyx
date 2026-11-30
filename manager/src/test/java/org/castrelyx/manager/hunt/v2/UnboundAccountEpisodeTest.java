package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("test")
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:unbound-account-episode;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
class UnboundAccountEpisodeTest {
  @Autowired PriorityHuntStore store;

  @Test void earlierFailureKeepsTheUnboundEpisodeIdAndSeparateClaimedAssetsStaySeparate() {
    Instant readAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    Instant first = readAt.minusSeconds(240);
    var receipts = new ArrayList<Map<String,Object>>();
    for (int i = 1; i <= 5; i++) receipts.add(login("host-a", i, first.plusSeconds(i), false));
    publish(receipts, readAt);
    var original = store.list(null).cases().getFirst();
    assertThat(original.match().priority()).isEqualTo("P3");
    assertThat(original.match().assetUid()).isNull();

    // Both endpoints report identical native IDs and timestamps through the same Agent.
    for (int i = 1; i <= 5; i++) receipts.add(login("host-b", i, first.plusSeconds(i), false));
    receipts.add(login("host-a", 0, first, false));
    receipts.add(login("host-a", 6, first.plusSeconds(6), true));
    publish(receipts, readAt.plusSeconds(1));
    publish(receipts, readAt.plusSeconds(2));

    var cases = store.list(null).cases();
    assertThat(cases).hasSize(2);
    assertThat(cases).filteredOn(item -> item.id().equals(original.id())).singleElement().satisfies(item -> {
      assertThat(item.match().firstSeenAt()).isEqualTo(first);
      assertThat(item.match().priority()).isEqualTo("P2");
      assertThat(item.match().attribution()).isEqualTo("UNKNOWN");
    });
    assertThat(cases).filteredOn(item -> !item.id().equals(original.id())).singleElement().satisfies(item -> {
      assertThat(item.match().firstSeenAt()).isEqualTo(first.plusSeconds(1));
      assertThat(item.match().priority()).isEqualTo("P3");
    });
  }

  private static Map<String,Object> login(String asset, int id, Instant at, boolean success) {
    return Map.of("source_type", "AGENT", "source_id", "shared-observer", "observed_asset_uid", asset,
        "id", "receipt-" + id, "at", at.toString(), "actor", "alice",
        "event_type", success ? "auth.login.success" : "pam.authentication.failure",
        "outcome", success ? "success" : "failure");
  }

  private void publish(List<Map<String,Object>> rows, Instant at) {
    var matches = PriorityHuntAccountDetector.correlate(rows, List.of(), List.of(), at);
    store.publish(at, new PriorityHunt.Scan("PARTIAL", "자산 귀속 대기", matches));
  }
}
