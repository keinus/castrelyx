package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("test")
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:independent-feed-schedule;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "manager.hunt.priority-enabled=false",
    "manager.hunt.intel-feed-url=http://invalid.example/public-feed",
    "manager.hunt.feed-initial-delay-ms=10", "manager.hunt.feed-check-interval-ms=30",
    "manager.hunt.feed-poll-interval-ms=150", "manager.hunt.feed-outage-ms=300"
})
class PriorityFeedSchedulingTest {
  @Autowired JdbcTemplate db;

  @Test void reportsAnUnreachableConfiguredFeedEvenWithTheHuntWorkerPaused() {
    // A non-HTTPS source is persistently unavailable without contacting any external service.
    await().atMost(Duration.ofSeconds(4)).untilAsserted(() -> assertThat(db.queryForObject(
        "select count(*) from alert_instances where state_key like 'public-feed:%' and status='ACTIVE'",
        Integer.class)).isEqualTo(1));
    assertThat(db.queryForObject("select count(*) from hunt_priority_state where last_attempt_at is not null",
        Integer.class)).isZero();
  }
}
