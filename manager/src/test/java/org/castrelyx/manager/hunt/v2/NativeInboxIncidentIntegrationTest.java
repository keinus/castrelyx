package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@ActiveProfiles("test")
@SpringBootTest(properties = {
    "manager.hunt.priority-enabled=true", "manager.hunt.priority-initial-delay-ms=500",
    "manager.hunt.priority-interval-ms=500", "manager.hunt.intel-feed-url=",
    "manager.incidents.webhook-url=castrelyx://inbox", "manager.incidents.dispatch-initial-delay-ms=200",
    "manager.incidents.dispatch-interval-ms=200"
})
@DirtiesContext
@EnabledIfEnvironmentVariable(named = "HUNT_TEST_CLICKHOUSE_URL", matches = ".+")
class NativeInboxIncidentIntegrationTest {
  private static final UnattendedIncidentFixture FIXTURE = new UnattendedIncidentFixture();
  private static final AtomicInteger consoleRequests = new AtomicInteger();
  private static HttpServer console;

  @Autowired JdbcTemplate db;
  @Autowired ObjectMapper json;
  @Autowired SecurityIncidentInbox inbox;
  @Autowired PriorityHuntStore store;

  @DynamicPropertySource
  static void isolatedServices(DynamicPropertyRegistry properties) throws Exception {
    FIXTURE.configure(properties);
    properties.add("spring.datasource.url",
        () -> "jdbc:h2:mem:" + FIXTURE.database + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    // The console URL is a link in the payload. The built-in recipient must never POST to it.
    console = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    console.createContext("/", exchange -> {
      try (exchange) {
        consoleRequests.incrementAndGet();
        exchange.sendResponseHeaders(204, -1);
      }
    });
    console.start();
    properties.add("manager.public-base-url", () -> "http://127.0.0.1:" + console.getAddress().getPort());
  }

  @AfterAll
  static void closeServices() throws Exception {
    if (console != null) console.stop(0);
    FIXTURE.close();
  }

  @Test
  void recordsOneNativeP1ReceiptWithoutLoginAndKeepsItVisibleAcrossFiltersAndReplays() throws Exception {
    Instant first = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(720);
    FIXTURE.seedIndicatorAndAgentBinding(db, first);
    var flows = FIXTURE.flows(first);
    FIXTURE.insert(flows);
    await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
        assertThat(store.list(null).cases()).anyMatch(i -> "P2".equals(i.match().priority()) && i.match().flowCount() == 21));
    var empty = inbox.list(null, 10, 0);
    assertThat(empty.items()).isEmpty();
    assertThat(latest(empty).isNull()).isTrue();
    assertThat(db.queryForObject("select count(*) from security_incident_notifications", Integer.class)).isZero();

    String agent = FIXTURE.agentConfirmation(first);
    FIXTURE.insert(List.of(agent));
    await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
        assertThat(db.queryForList("select status from security_incident_notifications", String.class))
            .containsExactly("INBOX"));
    var page = inbox.list(null, 10, 0);
    assertThat(page.notificationConfigured()).isTrue();
    assertThat(page.notificationChannel()).isEqualTo("CASTRELYX");
    assertThat(page.total()).isOne();
    assertThat(page.openCount()).isOne();
    assertThat(page.items()).singleElement();
    var incident = page.items().getFirst();
    assertThat(incident.priority()).isEqualTo("P1");
    assertThat(incident.status()).isEqualTo("OPEN");
    assertThat(incident.notificationStatus()).isEqualTo("INBOX");
    assertThat(incident.notificationAttempts()).isOne();
    assertThat(incident.notifiedAt()).isNotNull();
    assertThat(incident.flowCount()).isEqualTo(21);
    assertThat(store.list(null).cases()).filteredOn(i -> "P1".equals(i.match().priority()))
        .extracting(PriorityHunt.Item::id).containsExactly(incident.caseId());
    Receipt receipt = receipt();
    assertThat(receipt.id()).isEqualTo(incident.id());
    assertThat(receipt.sentAt()).isEqualTo(incident.notifiedAt());
    var payload = json.readTree(receipt.payload());
    assertThat(payload.path("event").asText()).isEqualTo("security_incident.opened");
    assertThat(payload.path("priority").asText()).isEqualTo("P1");
    assertThat(payload.path("incidentId").asText()).isEqualTo(incident.id());
    assertThat(payload.path("link").asText()).isEqualTo("/#incident/" + incident.id());
    assertThat(payload.path("assetUid").asText()).isEqualTo("lab-endpoint");
    assertThat(payload.path("destinationIp").asText()).isEqualTo(UnattendedIncidentFixture.DESTINATION);
    assertThat(payload.path("flowCount").asInt()).isEqualTo(21);

    var notification = latest(page);
    assertThat(notification.path("incidentId").asText()).isEqualTo(incident.id());
    assertThat(notification.path("title").asText()).isEqualTo(incident.title());
    assertThat(Instant.parse(notification.path("receivedAt").asText())).isEqualTo(receipt.sentAt());
    var filtered = inbox.list(SecurityIncidentInbox.Status.RESOLVED, 1, 0);
    assertThat(filtered.items()).isEmpty();
    assertThat(latest(filtered)).isEqualTo(notification);
    assertThat(consoleRequests.get()).isZero();

    var retransmission = new ArrayList<>(flows);
    retransmission.add(agent);
    FIXTURE.insert(retransmission);
    Instant inserted = Instant.now();
    await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
      var checkpoint = db.queryForObject("select live_until from hunt_priority_windows where scope_id not in (?,?,?)",
          Timestamp.class, PriorityHuntScheduler.ACCOUNT_SCOPE, PriorityHuntScheduler.NOVEL_SCOPE,
          PriorityHuntScheduler.FIREWALL_SCOPE);
      assertThat(checkpoint.toInstant()).isAfter(inserted);
    });
    assertThat(FIXTURE.rawRowCount()).isEqualTo(44);
    assertThat(receipt()).isEqualTo(receipt);
    var replay = inbox.list(null, 10, 0);
    assertThat(replay.items()).containsExactly(incident);
    assertThat(latest(replay)).isEqualTo(notification);
    assertThat(db.queryForObject("select count(*) from security_incidents", Integer.class)).isOne();
    assertThat(db.queryForObject("select count(*) from user_sessions", Integer.class)).isZero();
    assertThat(consoleRequests.get()).isZero();
  }

  private JsonNode latest(SecurityIncidentInbox.Page page) {
    return json.valueToTree(page).path("latestInboxNotification");
  }

  private record Receipt(String id, String status, int attempts, Instant sentAt, String payload) {}

  private Receipt receipt() {
    return db.queryForObject("select incident_id,status,attempts,sent_at,payload_json from security_incident_notifications",
        (r, n) -> new Receipt(r.getString("incident_id"), r.getString("status"), r.getInt("attempts"),
            r.getTimestamp("sent_at").toInstant(), r.getString("payload_json")));
  }
}
