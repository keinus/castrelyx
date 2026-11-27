package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("test")
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:incident-publication;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
class SecurityIncidentPublicationTest {
  @Autowired PriorityHuntStore store;
  @Autowired JdbcTemplate db;
  private final Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

  @BeforeEach void clean() {
    db.update("delete from security_incident_notifications");
    db.update("delete from security_incidents where merged_into is not null");
    db.update("delete from security_incidents");
    db.update("delete from hunt_priority_cases where merged_into is null");
  }

  private PriorityHunt.Match sample(String key, String kind, String priority, int start, int end) {
    String asset = priority.equals("P1") ? "asset-a" : null;
    return new PriorityHunt.Match(key, "위협 IP로 반복 연결", asset, asset, "10.0.1.5", "203.0.113.84",
        "router-a", priority, asset == null ? "MEDIUM" : "HIGH", now.plusSeconds(start), now.plusSeconds(end),
        24, List.of("위협 지표와 성립한 연결 대조"), List.of(),
        List.of(new PriorityHunt.Evidence(key + start, "router-a", "zeek.conn", now.plusSeconds(start), "연결")),
        List.of(key + start)).describe(kind, "ip", "203.0.113.84", asset == null ? "UNKNOWN" : "CONFIRMED", List.of());
  }

  private void publish(PriorityHunt.Match... matches) {
    store.publish(now, new PriorityHunt.Scan("PARTIAL", "부분 분석", List.of(matches)));
  }

  @Test void promotionAndConcurrentReplaysKeepOneIncidentAndOneOpeningNotification() throws Exception {
    var p2 = sample("periodic", "IP_PERIODIC", "P2", -60, -10);
    publish(p2, sample("account", "ACCOUNT_SEQUENCE", "P1", -300, -200),
        sample("direct", "IOC_OBSERVATION", "P2", -600, -400));
    assertThat(db.queryForList("select id from security_incidents")).isEmpty();
    var p1 = sample("periodic", "IP_PERIODIC", "P1", -60, -10);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      Callable<Void> replay = () -> { start.await(); publish(p1); return null; };
      var a = workers.submit(replay);
      var b = workers.submit(replay);
      start.countDown();
      a.get(10, TimeUnit.SECONDS);
      b.get(10, TimeUnit.SECONDS);
    }
    String id = db.queryForObject("select id from security_incidents", String.class);
    db.update("update security_incidents set status='RESOLVED',resolved_by='analyst' where id=?", id);
    db.update("update security_incident_notifications set status='SENT',attempts=1,sent_at=? where incident_id=?", Timestamp.from(now), id);
    publish(p1, p2);
    assertThat(db.queryForObject("select id from security_incidents where status='RESOLVED' and resolved_by='analyst'", String.class)).isEqualTo(id);
    assertThat(db.queryForList("select status from security_incident_notifications", String.class)).containsExactly("SENT");
  }

  @Test void contradictoryEvidenceInOneScanDoesNotIssueAPageForAProvisionalP1() {
    var p1 = sample("periodic", "IP_PERIODIC", "P1", -60, -10);
    var conflict = p1.withAttribution(null, null, "AMBIGUOUS", List.of("asset-a", "asset-b"), null, "자산 귀속 충돌");
    publish(p1, conflict);
    assertThat(store.list(null).cases()).singleElement().satisfies(item -> assertThat(item.match().priority()).isEqualTo("P2"));
    assertThat(db.queryForList("select id from security_incidents")).isEmpty();
    assertThat(db.queryForList("select incident_id from security_incident_notifications")).isEmpty();
  }

  @Test void failureToEnqueueRollsBackTheCandidateAndTheIncidentTogether() {
    var match = sample("atomic", "IP_PERIODIC", "P1", -120, -10);
    db.execute("alter table security_incident_notifications add constraint fail_opening_for_test check(status<>'PENDING')");
    try {
      assertThatThrownBy(() -> publish(match)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
      assertThat(store.list(null).cases()).isEmpty();
      assertThat(db.queryForList("select id from security_incidents")).isEmpty();
    } finally {
      db.execute("alter table security_incident_notifications drop constraint fail_opening_for_test");
    }
    publish(match);
    assertThat(db.queryForList("select status from security_incident_notifications", String.class)).containsExactly("PENDING");
  }

  @ParameterizedTest
  @CsvSource({"SENT,PENDING", "INBOX,PENDING", "INBOX,RETRY", "INBOX,SENDING"})
  void bridgingEpisodesKeepsDeliveredIdentityAndSuppressesTheOtherUnfinishedPage(String receipt, String unfinished) {
    var first = sample("one", "IP_PERIODIC", "P1", -4200, -4000);
    var second = sample("one", "IP_PERIODIC", "P1", -400, -200);
    publish(first, second);
    var ids = db.queryForList("select id from security_incidents order by first_seen_at", String.class);
    assertThat(ids).hasSize(2);
    String delivered = ids.getLast(), other = ids.getFirst();
    db.update("update security_incidents set opened_at=? where id=?",Timestamp.from(now.minusSeconds(10)),other);
    db.update("update security_incident_notifications set status=? where incident_id=?",unfinished,other);
    db.update("update security_incident_notifications set status=?,attempts=1,sent_at=? where incident_id=?",
        receipt,Timestamp.from(now),delivered);
    var bridge = sample("one", "IP_PERIODIC", "P1", -2300, -2100);
    publish(bridge);
    publish(first, second, bridge);
    assertThat(db.queryForList("select id from security_incidents where merged_into is null", String.class)).containsExactly(delivered);
    assertThat(db.queryForObject("select merged_into from security_incidents where id=?", String.class, other)).isEqualTo(delivered);
    assertThat(db.queryForList("select status from security_incident_notifications", String.class)).containsExactlyInAnyOrder("SUPERSEDED",receipt);
  }
}
