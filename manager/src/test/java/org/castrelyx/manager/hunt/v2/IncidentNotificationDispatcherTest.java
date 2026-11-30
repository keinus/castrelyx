package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.castrelyx.manager.config.ManagerProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.test.context.support.TestPropertySourceUtils;

class IncidentNotificationDispatcherTest {
  private static final Instant NOW = Instant.parse("2026-11-20T12:00:00Z");
  private static final String INBOX = "castrelyx://inbox";
  private final String id = UUID.randomUUID().toString();
  private final ObjectMapper json = new ObjectMapper();
  private final List<Received> deliveries = new CopyOnWriteArrayList<>();
  private final AtomicInteger response = new AtomicInteger(204);
  private final CountDownLatch received = new CountDownLatch(1);
  private final CountDownLatch release = new CountDownLatch(1);
  private HttpServer server;
  private EmbeddedDatabase database;
  private JdbcTemplate db;
  private String url;
  private volatile boolean holdResponse;
  private volatile boolean loseResponse;

  private record Received(String key, String auth, String body, String path) {}

  @BeforeEach void setup() throws Exception {
    database = new EmbeddedDatabaseBuilder().setName("notification_" + UUID.randomUUID() + ";MODE=MySQL")
        .setType(EmbeddedDatabaseType.H2)
        .addScript("classpath:db/migration/V21__Shared_security_incidents.sql")
        .addScript("classpath:db/migration/V23__Incident_assessments.sql").build();
    db = new JdbcTemplate(database);
    enqueue(id);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try (exchange) {
        deliveries.add(new Received(exchange.getRequestHeaders().getFirst("Idempotency-Key"),
            exchange.getRequestHeaders().getFirst("Authorization"),
            new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
            exchange.getRequestURI().getPath()));
        received.countDown();
        if (holdResponse) {
          try { release.await(5, TimeUnit.SECONDS); }
          catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (loseResponse) return;
        if (response.get() == 307) exchange.getResponseHeaders().add("Location", "/redirected");
        exchange.sendResponseHeaders(response.get(), -1);
      }
    });
    server.start();
    url = "http://127.0.0.1:" + server.getAddress().getPort() + "/notify";
  }

  private void enqueue(String incidentId) {
    Timestamp at = Timestamp.from(NOW);
    db.update("""
        insert into security_incidents(id,case_id,title,asset_uid,destination_ip,flow_count,first_seen_at,last_seen_at,opened_at,match_json)
        values (?,?,'Private case title','asset-123','203.0.113.4',4,?,?,?,'{"raw":"private evidence"}')
        """, incidentId, incidentId, at, at, at);
    db.update("insert into security_incident_notifications(incident_id,status,attempts,next_attempt_at) values (?,'PENDING',0,?)",
        incidentId, Timestamp.from(NOW));
  }

  @AfterEach void close() {
    release.countDown();
    server.stop(0);
    database.shutdown();
  }

  private IncidentNotificationDispatcher worker(String endpoint, Instant now) {
    return worker(endpoint, now, "https://manager.example.test/console/");
  }

  private IncidentNotificationDispatcher worker(String endpoint, Instant now, String publicBaseUrl) {
    return new IncidentNotificationDispatcher(db, json, Clock.fixed(now, ZoneOffset.UTC), endpoint, "test-token",
        new ManagerProperties("", publicBaseUrl, null));
  }

  private String status() {
    return db.queryForObject("select status from security_incident_notifications where incident_id=?", String.class,id);
  }

  @Test void deliversOnceWithoutLoginEvenAcrossRestarts() throws Exception {
    worker(url, NOW).dispatch();
    worker(url, NOW.plusSeconds(3600)).dispatch();
    assertThat(status()).isEqualTo("SENT");
    assertThat(deliveries).hasSize(1);
    var delivery = deliveries.getFirst();
    assertThat(delivery.auth()).isEqualTo("Bearer test-token");
    assertThat(delivery.key()).isEqualTo("incident-opened-" + id);
    var expected = json.readTree("""
        {"event":"security_incident.opened","priority":"P1","incidentId":"%s",
        "link":"/#incident/%s","incidentUrl":"https://manager.example.test/console/#incident/%s",
        "assetUid":"asset-123","destinationIp":"203.0.113.4","flowCount":4}
        """.formatted(id,id,id));
    var actual = (ObjectNode) json.readTree(delivery.body());
    assertThat(actual.path("text").asText()).contains("P1", "주기", "asset-123", "203.0.113.4", "4회",
        "https://manager.example.test/console/#incident/" + id);
    actual.remove("text");
    assertThat(actual).isEqualTo(expected);
  }

  @TestConfiguration(proxyBeanMethods = false)
  @EnableScheduling
  static class Scheduling {}

  @Test void schedulerDeliversWithNoHttpRequestToTheManager() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
          "manager.incidents.dispatch-initial-delay-ms=0", "manager.incidents.dispatch-interval-ms=50");
      context.register(Scheduling.class);
      context.registerBean(IncidentNotificationDispatcher.class, () -> worker(url, NOW));
      context.refresh();
      assertThat(received.await(4, TimeUnit.SECONDS)).isTrue();
      org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3))
          .untilAsserted(() -> assertThat(status()).isEqualTo("SENT"));
    }
  }

  @Test void omitsAnAbsoluteLinkContainingCredentials() throws Exception {
    worker(url, NOW,"https://manager.example.test/?token=private-value").dispatch();
    var body = json.readTree(deliveries.getFirst().body());
    assertThat(body.has("incidentUrl")).isFalse();
    assertThat(body.path("link").asText()).isEqualTo("/#incident/" + id);
    assertThat(deliveries.getFirst().body()).doesNotContain("private-value", "test-token");
  }

  @Test void retriesWithSameKeyOnlyOnceDueAndDoesNotFollowRedirect() {
    response.set(307);
    worker(url, NOW).dispatch();
    assertThat(status()).isEqualTo("RETRY");
    response.set(204);
    db.update("update security_incidents set flow_count=8,asset_uid='corrected-uid' where id=?", id);
    worker(url, NOW.plusSeconds(29)).dispatch();
    assertThat(deliveries).hasSize(1);
    worker(url, NOW.plusSeconds(30)).dispatch();
    assertThat(status()).isEqualTo("SENT");
    assertThat(deliveries).extracting(Received::key).containsExactly("incident-opened-" + id,"incident-opened-" + id);
    assertThat(deliveries).extracting(Received::path).containsOnly("/notify");
    assertThat(deliveries.getLast().body()).isEqualTo(deliveries.getFirst().body());
  }

  @Test void twoWorkersShareAnExclusiveLease() throws Exception {
    holdResponse = true;
    try (var pool = Executors.newSingleThreadExecutor()) {
      var active = pool.submit(() -> worker(url, NOW).dispatch());
      try {
        assertThat(received.await(4, TimeUnit.SECONDS)).isTrue();
        assertThat(status()).isEqualTo("SENDING");
        worker(url, NOW.plusSeconds(1)).dispatch();
      } finally { release.countDown(); }
      active.get(5, TimeUnit.SECONDS);
    }
    assertThat(deliveries).hasSize(1);
    assertThat(status()).isEqualTo("SENT");
  }

  @Test void unknownReceiptAfterWritingRequestStopsAutomaticRetries() {
    loseResponse = true;
    worker(url, NOW).dispatch();
    worker(url, NOW.plusSeconds(3600)).dispatch();
    assertThat(status()).isEqualTo("UNCERTAIN");
    assertThat(deliveries).hasSize(1);
  }

  @Test void obsoleteVersionIsHeldAtDeliveryEvenWhenIncidentIsConfirmed() {
    db.update("update security_incidents set assessment_version=2 where id=?", id);
    worker(url, NOW).dispatch();
    assertThat(status()).isEqualTo("HELD");
    assertThat(deliveries).isEmpty();
    assertThat(db.queryForObject("select attempts from security_incident_notifications where incident_id=?", Integer.class, id)).isZero();
  }

  @Test void reclaimsExpiredLeaseButSkipsMergedIncidents() {
    db.update("update security_incident_notifications set status='SENDING', lease_token='abandoned', lease_until=?",
        Timestamp.from(NOW.minusSeconds(1)));
    String duplicate = UUID.randomUUID().toString();
    enqueue(duplicate);
    db.update("update security_incidents set merged_into=? where id=?", id, duplicate);
    worker(url, NOW).dispatch();
    assertThat(deliveries).hasSize(1);
    assertThat(deliveries.getFirst().key()).isEqualTo("incident-opened-" + id);
    assertThat(status()).isEqualTo("SENT");
  }

  @Test void leavesQueuedNotificationsPendingWithoutADestination() {
    var worker = worker("", NOW);
    assertThat(worker.configured()).isFalse();
    worker.dispatch();
    assertThat(status()).isEqualTo("PENDING");
    assertThat(deliveries).isEmpty();
  }

  @Test void freshManagerWithNoDestinationSettingDeliversToSharedInbox() {
    try (var context = new AnnotationConfigApplicationContext()) {
      var sources = context.getEnvironment().getPropertySources();
      sources.remove("systemEnvironment");
      sources.remove("systemProperties");
      new ConfigDataApplicationContextInitializer().initialize(context);
      context.registerBean(JdbcTemplate.class, () -> db);
      context.registerBean(ObjectMapper.class, () -> json);
      context.registerBean(Clock.class, () -> Clock.fixed(NOW, ZoneOffset.UTC));
      context.registerBean(ManagerProperties.class, () -> new ManagerProperties("", null, null));
      context.registerBean(IncidentNotificationDispatcher.class);
      context.refresh();
      context.getBean(IncidentNotificationDispatcher.class).dispatch();
    }
    assertThat(status()).isEqualTo("INBOX");
    assertThat(deliveries).isEmpty();
  }

  @Test void accountOpeningIncludesEvidenceCountWithoutPublishingPrivateAccountOrNetworkFields() throws Exception {
    db.update("""
        update security_incidents set detection_kind='ACCOUNT_SEQUENCE',subject_type='account',
          subject_value='sensitive-account',evidence_count=8,flow_count=null,destination_ip=null where id=?
        """, id);
    worker(url, NOW).dispatch();
    var delivery = deliveries.getFirst();
    var body = json.readTree(delivery.body());
    assertThat(body.path("subjectType").asText()).isEqualTo("account");
    assertThat(body.path("evidenceCount").asInt()).isEqualTo(8);
    assertThat(body.has("destinationIp")).isFalse();
    assertThat(body.has("flowCount")).isFalse();
    assertThat(delivery.body()).doesNotContain("sensitive-account", "private evidence");
  }

  @Test void concurrentNativeWorkersDeliverQueuedOpeningsOnceAndWebhookModeKeepsTheReceipt() throws Exception {
    worker("",NOW).dispatch();
    Instant at = NOW.plusSeconds(60);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      java.util.concurrent.Callable<Void> dispatch = () -> { start.await(); worker(INBOX,at).dispatch(); return null; };
      var first = workers.submit(dispatch);
      var second = workers.submit(dispatch);
      start.countDown();
      first.get(5,TimeUnit.SECONDS);
      second.get(5,TimeUnit.SECONDS);
    }
    worker(INBOX,at.plusSeconds(300)).dispatch();
    worker(url,at.plusSeconds(300)).dispatch();
    var receipt = db.queryForMap("select status,attempts,sent_at,payload_json,lease_token,lease_until,last_error"
        + " from security_incident_notifications where incident_id=?",id);
    assertThat(receipt).containsEntry("status","INBOX").containsEntry("attempts",1)
        .containsEntry("sent_at",Timestamp.from(at)).containsEntry("lease_token",null)
        .containsEntry("lease_until",null).containsEntry("last_error",null);
    var payload = json.readTree((String)receipt.get("payload_json"));
    assertThat(payload.path("event").asText()).isEqualTo("security_incident.opened");
    assertThat(payload.path("incidentId").asText()).isEqualTo(id);
    assertThat(payload.path("link").asText()).isEqualTo("/#incident/" + id);
    assertThat(payload.path("assetUid").asText()).isEqualTo("asset-123");
    assertThat(deliveries).isEmpty();
    var mapper = json.copy().findAndRegisterModules();
    for (String endpoint : List.of(INBOX,url,"")) {
      var inbox = new SecurityIncidentInbox(db,mapper,worker(endpoint,at));
      var page = mapper.valueToTree(inbox.list(null,5,0));
      String channel = endpoint.equals(INBOX) ? "CASTRELYX" : endpoint.equals(url) ? "WEBHOOK" : "NONE";
      assertThat(page.path("notificationChannel").asText()).isEqualTo(channel);
      assertThat(page.path("notificationConfigured").asBoolean()).isEqualTo(!endpoint.isEmpty());
      assertThat(page.path("latestInboxNotification").path("incidentId").asText()).isEqualTo(id);
      assertThat(page.path("items").get(0).path("notificationStatus").asText()).isEqualTo("INBOX");
    }
  }

  @Test void nativeRetryUsesTheOriginalQueuedPayloadAndLeavesSentWebhooksInTheirOwnChannel() throws Exception {
    response.set(503);
    worker(url,NOW).dispatch();
    assertThat(status()).isEqualTo("RETRY");
    String original = deliveries.getFirst().body();
    String sent = UUID.randomUUID().toString();
    enqueue(sent);
    response.set(204);
    worker(url,NOW.plusSeconds(1)).dispatch();
    db.update("update security_incidents set asset_uid='updated' where id=?",id);
    worker(INBOX,NOW.plusSeconds(29)).dispatch();
    assertThat(status()).isEqualTo("RETRY");
    worker(INBOX,NOW.plusSeconds(30)).dispatch();
    assertThat(status()).isEqualTo("INBOX");
    assertThat(db.queryForObject("select payload_json from security_incident_notifications where incident_id=?",String.class,id))
        .isEqualTo(original);
    assertThat(db.queryForObject("select attempts from security_incident_notifications where incident_id=?",Integer.class,id))
        .isEqualTo(2);
    assertThat(db.queryForObject("select status from security_incident_notifications where incident_id=?",String.class,sent))
        .isEqualTo("SENT");
    assertThat(deliveries).hasSize(2);
  }

  @Test void nativeDeliveryWaitsForLiveLeaseAndSkipsMergedOpeningsOnRecovery() {
    String alias = UUID.randomUUID().toString();
    enqueue(alias);
    db.update("update security_incidents set merged_into=? where id=?",id,alias);
    db.update("update security_incident_notifications set status='SENDING',attempts=1,lease_token='inflight',"
        + "lease_until=? where incident_id=?",Timestamp.from(NOW.plusSeconds(60)),id);
    worker(INBOX,NOW).dispatch();
    assertThat(status()).isEqualTo("SENDING");
    worker(INBOX,NOW.plusSeconds(60)).dispatch();
    assertThat(status()).isEqualTo("INBOX");
    assertThat(db.queryForObject("select status from security_incident_notifications where incident_id=?",String.class,alias))
        .isEqualTo("SUPERSEDED");
    assertThat(db.queryForObject("select count(*) from security_incident_notifications where sent_at is not null",Integer.class))
        .isEqualTo(1);
    assertThat(deliveries).isEmpty();
  }

  @Test void expiredInFlightWebhookWithUnknownReceiptStopsWithoutIssuingANativeReceipt() throws Exception {
    holdResponse = true;
    Instant recoveredAt = NOW.plusSeconds(61);
    try (var pool = Executors.newSingleThreadExecutor()) {
      var original = pool.submit(() -> worker(url,NOW).dispatch());
      try {
        assertThat(received.await(4,TimeUnit.SECONDS)).isTrue();
        worker(INBOX,recoveredAt).dispatch();
        assertThat(status()).isEqualTo("UNCERTAIN");
      } finally { release.countDown(); }
      original.get(5,TimeUnit.SECONDS);
    }
    var receipt = db.queryForMap("select status,sent_at,attempts,payload_json from security_incident_notifications where incident_id=?",id);
    assertThat(receipt).containsEntry("status","UNCERTAIN").containsEntry("sent_at",null)
        .containsEntry("attempts",1).containsEntry("payload_json",deliveries.getFirst().body());
    worker(url, recoveredAt.plusSeconds(3600)).dispatch();
    assertThat(deliveries).hasSize(1);
  }

  @Test void correctionWhileWebhookWaitsForAcknowledgementFencesLateCompletionAndRetries() throws Exception {
    holdResponse = true;
    try (var pool = Executors.newSingleThreadExecutor()) {
      var active = pool.submit(() -> worker(url, NOW).dispatch());
      try {
        assertThat(received.await(4, TimeUnit.SECONDS)).isTrue();
        var correction = new PriorityHunt.Match("key", "귀속 재검토", null, null, "", "203.0.113.4",
            "sensor", "P2", "MEDIUM", NOW, NOW, 4, List.of("자산 귀속 충돌"), List.of(), List.of())
            .describe("IP_PERIODIC", "ip", "203.0.113.4", "AMBIGUOUS", List.of("asset-123","asset-b"));
        new SecurityIncidentPublication(db).openOrRefresh(id, correction,
            json.copy().findAndRegisterModules().writeValueAsString(correction), NOW.plusSeconds(1));
        assertThat(status()).isEqualTo("UNCERTAIN");
      } finally { release.countDown(); }
      active.get(5, TimeUnit.SECONDS);
    }
    worker(url, NOW.plusSeconds(3600)).dispatch();
    assertThat(status()).isEqualTo("UNCERTAIN");
    assertThat(deliveries).hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"http://example.test/secret-path", "file:///secret-path",
      "https://name:secret-path@example.test/notify", "http://127.0.0.1.evil.test/secret-path",
      "castrelyx://INBOX", "castrelyx://inbox/", "castrelyx://inbox?secret-path", " castrelyx://inbox"})
  void rejectsUnsafeDestinationsWithoutEchoingCredentials(String value) {
    assertThatThrownBy(() -> worker(value, NOW)).isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("secret-path");
  }
}
