package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import org.castrelyx.manager.config.ManagerProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("test")
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:incident-publication;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
class SecurityIncidentPublicationTest {
  @Autowired PriorityHuntStore store;
  @Autowired JdbcTemplate db;
  @Autowired SecurityIncidentInbox inbox;
  @Autowired SecurityIncidentPublication publication;
  @Autowired ObjectMapper json;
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

  private PriorityHunt.Match account() {
    var evidence = new ArrayList<PriorityHunt.Evidence>();
    List<String> kinds = List.of("auth.login.failure", "auth.login.failure", "auth.login.failure",
        "auth.login.failure", "auth.login.failure", "auth.login.success", "auth.privilege.sudo", "process.network");
    for (int i = 0; i < kinds.size(); i++)
      evidence.add(new PriorityHunt.Evidence("event-" + i, "agent-a", kinds.get(i), now.minusSeconds(90 - i),
          kinds.get(i), "DIRECT", "origin-" + i));
    var first = evidence.getFirst();
    String key = HuntWorkspace.hash(String.join("\0", "account-sequence-v2", "agent-a", "asset-a", "alice",
        first.id(), first.at().toString()));
    return new PriorityHunt.Match(key, "권한 실행 이후 외부 연결", "asset-a", "호스트 A", "10.0.0.1",
        "203.0.113.40", "agent-a", "P1", "HIGH", first.at(), evidence.getLast().at(), 8,
        List.of("로그인 세션 대조"), List.of(), evidence, evidence.stream().map(PriorityHunt.Evidence::id).toList(),
        "ACCOUNT_SEQUENCE", "account", "alice", "CONFIRMED", List.of());
  }

  @Test void verifiedAccountReplayOpensOneSharedIncidentWithAccountEvidence() {
    var account = account();
    var timeline = new ArrayList<>(account.evidence());
    var network = timeline.getLast();
    timeline.add(new PriorityHunt.Evidence("copy", network.source(), "related.connection", network.at(),
        "같은 원본의 정규화 기록", "DIRECT", network.originId()));
    timeline.add(new PriorityHunt.Evidence("notice", network.source(), "sensor.notice", network.at(),
        "같은 원본에서 파생된 경고", "DERIVED", network.originId()));
    account = account.withEvidence(timeline, List.of());
    publish(account);
    publish(account, account);
    var page = inbox.list(null, 10, 0);
    assertThat(page.total()).isOne();
    var summary = json.valueToTree(page.items().getFirst());
    assertThat(summary.path("detectionKind").asText()).isEqualTo("ACCOUNT_SEQUENCE");
    assertThat(summary.path("subjectType").asText()).isEqualTo("account");
    assertThat(summary.path("subject").asText()).isEqualTo("alice");
    assertThat(summary.path("evidenceCount").asInt()).isEqualTo(8);
    assertThat(summary.path("destinationIp").isNull()).isTrue();
    assertThat(summary.path("flowCount").isNull()).isTrue();
    assertThat(json.valueToTree(inbox.detail(summary.path("id").asText())).path("match").path("evidence")).hasSize(10);
    assertThat(db.queryForList("select status from security_incident_notifications", String.class)).containsExactly("PENDING");
  }

  @Test void deliveredNativeLinkOpensCorrectedIncidentAndKeepsItsOriginalReceipt() throws Exception {
    var match = sample("native-correction", "IP_PERIODIC", "P1", -120, -40);
    publish(match);
    var worker = new IncidentNotificationDispatcher(db, json, Clock.fixed(now, ZoneOffset.UTC),
        "castrelyx://inbox", "", new ManagerProperties("", null, null));
    try {
      worker.dispatch();
      var receipt = db.queryForObject("select payload_json from security_incident_notifications", String.class);
      String id = json.readTree(receipt).path("incidentId").asText();
      assertThat(json.readTree(receipt).path("link").asText()).isEqualTo("/#incident/" + id);
      assertThat(inbox.list(null, 5, 0).latestInboxNotification().incidentId()).isEqualTo(id);
      publish(match.withAttribution(null, null, "AMBIGUOUS", List.of("asset-a", "asset-b"), null, "귀속 충돌"));
      worker.dispatch();
      var corrected = inbox.detail(id).summary();
      assertThat(corrected.priority()).isEqualTo("P2");
      assertThat(corrected.notificationStatus()).isEqualTo("INBOX");
      assertThat(corrected.notifiedAt()).isEqualTo(now);
      assertThat(corrected.notificationAttempts()).isOne();
      assertThat(inbox.list(null, 5, 0).latestInboxNotification()).isNull();
      assertThat(db.queryForObject("select payload_json from security_incident_notifications", String.class)).isEqualTo(receipt);
    } finally {
      worker.stop();
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {-30, -81})
  void laterDisputeKeepsOriginalAssessmentAndWorkflowWhileHoldingOpening(int freshEventSecond) {
    var wire = sample("disputed", "IP_PERIODIC", "P1", -150, -80);
    var initial = new ArrayList<>(wire.evidence());
    initial.add(new PriorityHunt.Evidence("initial-process", "agent-a", "process.network", now.minusSeconds(100),
        "최초 자산 귀속을 확인한 프로세스", "DIRECT", "asset-a-first-connection"));
    var match = wire.withEvidence(initial, List.of());
    publish(match);
    var before = inbox.list(null, 5, 0).items().getFirst();
    assertThat(inbox.list(null, 5, 0).openCount()).isOne();
    var conflict = match.withAttribution(null, null, "AMBIGUOUS", List.of("asset-a", "asset-b"), null, "귀속 충돌");
    publish(conflict);
    publish(conflict);
    var corrected = json.valueToTree(inbox.detail(before.id()));
    assertThat(corrected.path("priority").asText()).isEqualTo("P2");
    assertThat(corrected.path("attribution").asText()).isEqualTo("AMBIGUOUS");
    assertThat(corrected.path("assetUid").isNull()).isTrue();
    assertThat(corrected.path("initialPriority").asText()).isEqualTo("P1");
    assertThat(corrected.path("initialAssetUid").asText()).isEqualTo("asset-a");
    assertThat(corrected.path("notificationStatus").asText()).isEqualTo("HELD");
    assertThat(corrected.path("assessments")).hasSize(2);
    assertThat(inbox.list(null, 5, 0).openCount()).isZero();
    inbox.transition(before.id(), SecurityIncidentInbox.Status.ACKNOWLEDGED, "reader-1");
    inbox.transition(before.id(), SecurityIncidentInbox.Status.RESOLVED, "reader-2");
    store.publish(now.plusSeconds(10), new PriorityHunt.Scan("PARTIAL", "이전 근거 재생", List.of(match)));
    assertThat(inbox.detail(before.id()).summary().priority()).isEqualTo("P2");
    var verified = sample("disputed", "IP_PERIODIC", "P1", -150, Math.max(-80, freshEventSecond));
    var evidence = new ArrayList<>(verified.evidence());
    evidence.add(new PriorityHunt.Evidence("agent-confirmation", "agent-a", "process.network", now.plusSeconds(freshEventSecond),
        "이후 자산의 프로세스와 일치한 연결", "DIRECT", "asset-a-new-connection"));
    store.publish(now.plusSeconds(60), new PriorityHunt.Scan("PARTIAL", "새 자산 근거",
        List.of(verified.withEvidence(evidence, List.of()))));
    var detail = json.valueToTree(inbox.detail(before.id()));
    assertThat(detail.path("priority").asText()).isEqualTo("P1");
    assertThat(detail.path("notificationStatus").asText()).isEqualTo("PENDING");
    assertThat(detail.path("status").asText()).isEqualTo("RESOLVED");
    assertThat(detail.path("acknowledgedBy").asText()).isEqualTo("reader-1");
    assertThat(detail.path("resolvedBy").asText()).isEqualTo("reader-2");
    assertThat(detail.path("assessments")).hasSize(3);
    assertThat(detail.path("assessmentVersion").asInt()).isEqualTo(3);
    assertThat(db.queryForList("select incident_id from security_incident_notifications", String.class)).containsExactly(before.id());
    store.publish(now.plusSeconds(120), new PriorityHunt.Scan("PARTIAL", "정정 전 귀속 충돌 재생", List.of(conflict)));
    var replay = json.valueToTree(inbox.detail(before.id()));
    assertThat(replay.path("assessmentVersion").asInt()).isEqualTo(3);
    assertThat(replay.path("notificationStatus").asText()).isEqualTo("PENDING");
    assertThat(replay.path("priority").asText()).isEqualTo("P1");
  }

  @ParameterizedTest
  @CsvSource({"SENT,SENT", "INBOX,INBOX", "RETRY,HELD"})
  void reconfirmationNeverResendsAnAttemptedOpening(String sent, String expected) throws Exception {
    var match = sample("delivered", "IP_PERIODIC", "P1", -150, -80);
    publish(match);
    var before = inbox.list(null, 5, 0).items().getFirst();
    db.update("update security_incident_notifications set status=?,attempts=1 where incident_id=?", sent, before.id());
    publish(match.withAttribution(null, null, "AMBIGUOUS", List.of("asset-a", "asset-b"), null, "귀속 충돌"));
    assertThat(inbox.detail(before.id()).summary().priority()).isEqualTo("P2");
    publication.openOrRefresh(before.caseId(), match, json.writeValueAsString(match), now.plusSeconds(60));
    assertThat(inbox.detail(before.id()).summary().notificationStatus()).isEqualTo(expected);
    assertThat(inbox.detail(before.id()).summary().notificationAttempts()).isOne();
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
  @CsvSource({"SENT,PENDING", "INBOX,PENDING", "INBOX,RETRY", "INBOX,SENDING", "UNCERTAIN,PENDING", "HELD,PENDING"})
  void bridgingEpisodesKeepsAttemptedIdentityAndSuppressesTheOtherUnfinishedPage(String receipt, String unfinished) {
    var first = sample("one", "IP_PERIODIC", "P1", -4200, -4000);
    var second = sample("one", "IP_PERIODIC", "P1", -400, -200);
    publish(first, second);
    var ids = db.queryForList("select id from security_incidents order by first_seen_at", String.class);
    assertThat(ids).hasSize(2);
    String delivered = ids.getLast(), other = ids.getFirst();
    db.update("update security_incidents set opened_at=? where id=?",Timestamp.from(now.minusSeconds(10)),other);
    db.update("update security_incident_notifications set status=? where incident_id=?",unfinished,other);
    db.update("update security_incident_notifications set status=?,attempts=1,sent_at=? where incident_id=?",
        receipt,List.of("INBOX","SENT").contains(receipt) ? Timestamp.from(now) : null,delivered);
    var bridge = sample("one", "IP_PERIODIC", "P1", -2300, -2100);
    publish(bridge);
    publish(first, second, bridge);
    assertThat(db.queryForList("select id from security_incidents where merged_into is null", String.class)).containsExactly(delivered);
    assertThat(db.queryForObject("select merged_into from security_incidents where id=?", String.class, other)).isEqualTo(delivered);
    assertThat(db.queryForList("select status from security_incident_notifications", String.class)).containsExactlyInAnyOrder("SUPERSEDED",receipt);
  }
}
