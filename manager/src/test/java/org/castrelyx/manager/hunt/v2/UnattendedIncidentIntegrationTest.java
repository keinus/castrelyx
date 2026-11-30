package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.castrelyx.manager.hunt.v2.UnattendedIncidentFixture.DESTINATION;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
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

/** Runs both production timers against canonical raw telemetry and a real loopback recipient. */
@ActiveProfiles("test")
@SpringBootTest(properties = {
    "manager.hunt.priority-enabled=true", "manager.hunt.priority-initial-delay-ms=500",
    "manager.hunt.priority-interval-ms=500", "manager.incidents.dispatch-initial-delay-ms=200",
    "manager.incidents.dispatch-interval-ms=200", "manager.hunt.intel-feed-url="
})
@DirtiesContext
@EnabledIfEnvironmentVariable(named = "HUNT_TEST_CLICKHOUSE_URL", matches = ".+")
class UnattendedIncidentIntegrationTest {
  private static final UnattendedIncidentFixture FIXTURE = new UnattendedIncidentFixture();
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final List<Delivery> deliveries = new CopyOnWriteArrayList<>();
  private static final String mariaBase = System.getenv("HUNT_TEST_MARIADB_BASE_URL");
  private static final String mariaUser = System.getenv("HUNT_TEST_MARIADB_USER");
  private static final String mariaPassword = System.getenv("HUNT_TEST_MARIADB_PASSWORD");
  private static HttpServer receiver;
  @Autowired JdbcTemplate db;
  @Autowired PriorityHuntStore store;

  private record Delivery(String method, String key, String body) {}

  @DynamicPropertySource
  static void isolatedServices(DynamicPropertyRegistry properties) throws Exception {
    FIXTURE.configure(properties);
    if (mariaBase == null) {
      properties.add("spring.datasource.url",
          () -> "jdbc:h2:mem:" + FIXTURE.database + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    } else {
      mariaAdmin("CREATE DATABASE " + FIXTURE.database + " CHARACTER SET utf8mb4");
      properties.add("spring.datasource.url", () -> mariaBase + "/" + FIXTURE.database);
      properties.add("spring.datasource.driver-class-name", () -> "org.mariadb.jdbc.Driver");
      properties.add("spring.datasource.username", () -> mariaUser);
      properties.add("spring.datasource.password", () -> mariaPassword);
    }
    receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    receiver.createContext("/on-call", exchange -> {
      try (exchange) {
        deliveries.add(new Delivery(exchange.getRequestMethod(), exchange.getRequestHeaders().getFirst("Idempotency-Key"),
            new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
        exchange.sendResponseHeaders(204, -1);
      }
    });
    receiver.start();
    properties.add("manager.incidents.webhook-url", () -> "http://127.0.0.1:" + receiver.getAddress().getPort() + "/on-call");
  }

  @AfterAll static void closeServices() throws Exception {
    try {
      if (receiver != null) receiver.stop(0);
      FIXTURE.close();
    } finally {
      if (mariaBase != null) mariaAdmin("DROP DATABASE IF EXISTS " + FIXTURE.database);
    }
  }

  @Test void pagesOnceWhenTheAgentConfirmsRepeatedRouterFlowsAndIgnoresRetransmission() throws Exception {
    Instant first = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(720);
    FIXTURE.seedIndicatorAndAgentBinding(db, first);
    var flows = FIXTURE.flows(first);
    FIXTURE.insert(flows);
    await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
        assertThat(store.list(null).cases()).anyMatch(item -> "IP_PERIODIC".equals(item.match().detectionKind())
            && "P2".equals(item.match().priority()) && item.match().flowCount() == 21));
    assertThat(count("security_incidents")).isZero();
    assertThat(count("security_incident_notifications")).isZero();
    assertThat(deliveries).isEmpty();
    assertThat(count("user_sessions")).isZero();

    String agent = FIXTURE.agentConfirmation(first);
    FIXTURE.insert(List.of(agent));
    await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
        assertThat(db.queryForList("select status from security_incident_notifications", String.class))
            .containsExactly("SENT"));
    String incident = db.queryForObject("select id from security_incidents", String.class);
    assertThat(db.queryForMap("select status,asset_uid,destination_ip,flow_count from security_incidents where id=?",incident))
        .containsEntry("status", "OPEN").containsEntry("asset_uid", "lab-endpoint")
        .containsEntry("destination_ip", DESTINATION).containsEntry("flow_count", 21);
    assertThat(deliveries).singleElement().satisfies(delivery -> {
      assertThat(delivery.method()).isEqualTo("POST");
      assertThat(delivery.key()).isEqualTo("incident-opened-" + incident);
      var payload = JSON.readTree(delivery.body());
      assertThat(payload.path("incidentId").asText()).isEqualTo(incident);
      assertThat(payload.path("priority").asText()).isEqualTo("P1");
      assertThat(payload.path("assetUid").asText()).isEqualTo("lab-endpoint");
      assertThat(payload.path("destinationIp").asText()).isEqualTo(DESTINATION);
      assertThat(payload.path("link").asText()).isEqualTo("/#incident/" + incident);
      assertThat(payload.path("flowCount").asInt()).isEqualTo(21);
      assertThat(payload.path("text").asText()).contains("lab-endpoint", DESTINATION, "21", incident);
    });

    var retransmission = new ArrayList<>(flows);
    retransmission.add(agent);
    FIXTURE.insert(retransmission);
    // The IOC lane advances its own checkpoint only after processing the overlapping source window.
    Instant replayInserted = Instant.now();
    assertThat(FIXTURE.rawRowCount()).isEqualTo(44);
    await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
      Timestamp checkpoint = db.queryForObject("select live_until from hunt_priority_windows where scope_id not in (?,?,?)",
          Timestamp.class, PriorityHuntScheduler.ACCOUNT_SCOPE, PriorityHuntScheduler.NOVEL_SCOPE,
          PriorityHuntScheduler.FIREWALL_SCOPE);
      assertThat(checkpoint).isNotNull();
      assertThat(checkpoint.toInstant()).isAfter(replayInserted);
    });
    assertThat(db.queryForList("select id from security_incidents", String.class)).containsExactly(incident);
    var outbox = db.queryForMap("select incident_id,status,attempts from security_incident_notifications");
    assertThat(outbox).containsEntry("incident_id", incident).containsEntry("status","SENT").containsEntry("attempts",1);
    assertThat(db.queryForObject("select flow_count from security_incidents where id=?", Integer.class, incident)).isEqualTo(21);
    assertThat(deliveries).hasSize(1);
    assertThat(count("user_sessions")).isZero();
    assertThat(count("alert_instances")).isZero();
  }

  private int count(String table) {
    return db.queryForObject("select count(*) from " + table, Integer.class);
  }

  private static void mariaAdmin(String statement) throws Exception {
    try (var connection = DriverManager.getConnection(mariaBase, mariaUser, mariaPassword);
         var command = connection.createStatement()) {
      command.executeUpdate(statement);
    }
  }
}
