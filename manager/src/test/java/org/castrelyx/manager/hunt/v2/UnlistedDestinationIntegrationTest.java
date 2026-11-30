package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.castrelyx.manager.telemetry.CanonicalTelemetrySchema;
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
    "manager.incidents.dispatch-initial-delay-ms=200", "manager.incidents.dispatch-interval-ms=200"
})
@DirtiesContext
@EnabledIfEnvironmentVariable(named = "HUNT_TEST_CLICKHOUSE_URL", matches = ".+")
class UnlistedDestinationIntegrationTest {
  private static final String DATABASE = "novel_destination_qa_" + UUID.randomUUID().toString().replace("-", "");
  private static final String ROUTER = "qa-edge";
  private static final String ROUTER_ASSET = "qa-edge-asset";
  private static final String SOURCE = "10.24.1.8";
  private static final String NEW = "93.184.216.34";
  private static final String FAMILIAR = "1.1.1.1";
  private static final String UNLINKED = "142.250.185.46";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final HttpClient HTTP = HttpClient.newHttpClient();
  private static final AtomicInteger DELIVERIES = new AtomicInteger();
  private static HttpServer receiver;

  @Autowired JdbcTemplate db;
  @Autowired PriorityHuntStore store;

  @DynamicPropertySource
  static void isolatedServices(DynamicPropertyRegistry properties) throws Exception {
    clickHouse("CREATE DATABASE " + DATABASE);
    clickHouse(CanonicalTelemetrySchema.createEvents(DATABASE));
    properties.add("manager.clickhouse.endpoint-url", () -> System.getenv("HUNT_TEST_CLICKHOUSE_URL"));
    properties.add("manager.clickhouse.database", () -> DATABASE);
    properties.add("manager.clickhouse.username", () -> "huntqa");
    properties.add("manager.clickhouse.password", () -> "huntqa-local-only");
    properties.add("spring.datasource.url",
        () -> "jdbc:h2:mem:" + DATABASE + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    receiver.createContext("/on-call", exchange -> {
      try (exchange) {
        DELIVERIES.incrementAndGet();
        exchange.sendResponseHeaders(204, -1);
      }
    });
    receiver.start();
    properties.add("manager.incidents.webhook-url",
        () -> "http://127.0.0.1:" + receiver.getAddress().getPort() + "/on-call");
  }

  @AfterAll
  static void closeServices() throws Exception {
    if (receiver != null) receiver.stop(0);
    clickHouse("DROP DATABASE IF EXISTS " + DATABASE);
  }

  @Test
  void recordsUnlistedPeriodicDestinationsAndPromotesOnlyTheOneWithItsOwnRouterWarning() throws Exception {
    Instant first = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(720);
    Instant middle = first.plusSeconds(300);
    db.update("insert into assets(asset_uid,name,asset_type) values(?,'QA router','ROUTER')", ROUTER_ASSET);
    db.update("insert into asset_source_bindings(asset_id,source_type,source_id,attributed_since)"
        + " select id,'SECURITY_ROUTER',?,? from assets where asset_uid=?", ROUTER,
        Timestamp.from(first.minus(8, ChronoUnit.DAYS)), ROUTER_ASSET);

    var rows = new ArrayList<String>();
    for (int daysAgo : List.of(6, 4, 2)) {
      rows.add(flow(first.minus(daysAgo, ChronoUnit.DAYS), "baseline-" + daysAgo, FAMILIAR, 40000));
    }
    for (int i = 0; i < 21; i++) {
      Instant at = first.plusSeconds(30L * i);
      rows.add(flow(at, "candidate-" + i, NEW, 42000 + i));
      rows.add(flow(at, "familiar-" + i, FAMILIAR, 43000 + i));
      rows.add(flow(at, "unlinked-" + i, UNLINKED, 44000 + i));
    }
    Instant warningAt = middle.plusSeconds(1);
    rows.add(warning(warningAt, "familiar-warning", "uid-familiar-10", FAMILIAR, 43010));
    rows.add(warning(warningAt, "wrong-uid-warning", "uid-with-no-connection", UNLINKED, 44010));
    insert(rows);
    completedCycleAfter(Instant.now());
    var observationIds = db.queryForList("select id from hunt_priority_cases where priority='P3'", String.class);
    assertThat(observationIds).hasSize(2);
    assertNoPage();

    String warning = warning(warningAt, "candidate-warning", "uid-candidate-10", NEW, 42010);
    insert(List.of(warning));
    var cases = completedCycleAfter(Instant.now()).cases().stream().filter(c -> c.match().priority().equals("P2")).toList();
    assertThat(cases).as("Priority queue with no configured IOC").hasSize(1);
    var item = cases.getFirst();
    assertThat(observationIds).contains(item.id());
    var match = item.match();
    assertThat(match.detectionKind()).isEqualTo("NEW_DESTINATION_PERIODIC");
    assertThat(match.priority()).isEqualTo("P2");
    assertThat(match.sourceIp()).isEqualTo(SOURCE);
    assertThat(match.destinationIp()).isEqualTo(NEW);
    assertThat(match.observer()).isEqualTo(ROUTER);
    assertThat(match.assetUid()).isNull();
    assertThat(match.flowCount()).isEqualTo(21);
    assertThat(match.firstSeenAt()).isEqualTo(first);
    assertThat(match.lastSeenAt()).isEqualTo(first.plusSeconds(600));

    String parentId = canonicalId("candidate-10");
    var parent = match.evidence().stream().filter(e -> parentId.equals(e.id())).toList();
    assertThat(parent).singleElement().satisfies(e -> {
      assertThat(e.source()).isEqualTo(ROUTER);
      assertThat(e.kind()).isEqualTo("zeek.conn");
      assertThat(e.relation()).isEqualTo("DIRECT");
      assertThat(e.at()).isEqualTo(middle);
    });
    String warningId = canonicalId("candidate-warning");
    assertThat(match.evidence()).filteredOn(e -> "DERIVED".equals(e.relation())).singleElement().satisfies(e -> {
      assertThat(e.id()).isEqualTo(warningId);
      assertThat(e.source()).isEqualTo(ROUTER);
      assertThat(e.kind()).isEqualTo("zeek.weird");
      assertThat(e.at()).isEqualTo(warningAt);
      assertThat(e.originId()).isEqualTo(parent.getFirst().originId());
      assertThat(e.summary()).contains("uid-candidate-10", "bad_TCP_checksum");
    });
    assertNoPage();

    rows.add(warning);
    insert(rows);
    var replay = completedCycleAfter(Instant.now());
    assertThat(clickHouse("SELECT count() FROM " + DATABASE + ".manager_events").strip()).isEqualTo("138");
    assertThat(replay.cases()).filteredOn(c -> c.match().priority().equals("P2")).singleElement().satisfies(replayed -> {
      assertThat(replayed.id()).isEqualTo(item.id());
      assertThat(replayed.match().priority()).isEqualTo("P2");
      assertThat(replayed.match().flowCount()).isEqualTo(21);
      assertThat(replayed.match().evidence()).containsExactlyInAnyOrderElementsOf(match.evidence());
    });
    assertThat(db.queryForObject("select count(*) from hunt_priority_cases", Integer.class)).isEqualTo(2);
    assertThat(db.queryForObject("select count(*) from hunt_priority_cases where priority='P3'", Integer.class)).isOne();
    assertNoPage();
  }

  private PriorityHunt.Queue completedCycleAfter(Instant inserted) {
    await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
      var checkpoints = db.queryForList("select live_until from hunt_priority_windows where scope_id=?",
          Timestamp.class, PriorityHuntScheduler.NOVEL_SCOPE);
      assertThat(checkpoints).singleElement().satisfies(t -> assertThat(t.toInstant()).isAfter(inserted));
    });
    var queue = store.list(null);
    assertThat(queue.lastSuccessAt()).isAfter(inserted);
    assertThat(queue.coverage()).filteredOn(c -> "NEW_DESTINATION_PERIODIC".equals(c.detector()))
        .singleElement().satisfies(c -> assertThat(c.status()).as(c.message()).isEqualTo("READY"));
    return queue;
  }

  private void assertNoPage() {
    assertThat(db.queryForObject("select count(*) from security_incidents", Integer.class)).isZero();
    assertThat(db.queryForObject("select count(*) from security_incident_notifications", Integer.class)).isZero();
    assertThat(db.queryForObject("select count(*) from user_sessions", Integer.class)).isZero();
    assertThat(DELIVERIES.get()).isZero();
  }

  private static String flow(Instant at, String id, String destination, int sourcePort) throws Exception {
    return row(at, id, "zeek.conn", "INFO", Map.of("uid", "uid-" + id, "id.orig_h", SOURCE,
        "id.resp_h", destination, "id.orig_p", sourcePort, "id.resp_p", 443, "proto", "tcp",
        "conn_state", "SF", "local_orig", true, "local_resp", false));
  }

  private static String warning(Instant at, String id, String uid, String destination, int sourcePort) throws Exception {
    return row(at, id, "zeek.weird", "WARNING", Map.of("uid", uid, "name", "bad_TCP_checksum",
        "id.orig_h", SOURCE, "id.resp_h", destination, "id.orig_p", sourcePort, "id.resp_p", 443, "proto", "tcp"));
  }

  private static String row(Instant at, String id, String kind, String severity, Map<String, ?> data) throws Exception {
    var raw = Map.of("id", id, "kind", kind, "source", kind.substring("zeek.".length()), "at", at.toString(), "data", data);
    var payload = Map.of("event_id", id, "log_family", "zeek", "event_type", kind, "severity", severity,
        "stored_at", at.toString(), "raw", raw);
    return JSON.writeValueAsString(Map.of("observed_at", at.toEpochMilli(), "asset_uid", ROUTER_ASSET,
        "source_type", "SECURITY_ROUTER", "source_id", ROUTER, "event_type", kind, "severity", severity,
        "event_json", JSON.writeValueAsString(payload)));
  }

  private static String canonicalId(String routerEventId) throws Exception {
    byte[] identity = String.join("\0", ROUTER_ASSET, "SECURITY_ROUTER", ROUTER, routerEventId)
        .getBytes(StandardCharsets.UTF_8);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity));
  }

  private static void insert(List<String> rows) throws Exception {
    clickHouse("INSERT INTO " + DATABASE + ".manager_events FORMAT JSONEachRow\n" + String.join("\n", rows));
  }

  private static String clickHouse(String sql) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(System.getenv("HUNT_TEST_CLICKHOUSE_URL")))
        .timeout(Duration.ofSeconds(30)).header("X-ClickHouse-User", "huntqa")
        .header("X-ClickHouse-Key", "huntqa-local-only").POST(HttpRequest.BodyPublishers.ofString(sql)).build();
    var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return response.body();
  }
}
