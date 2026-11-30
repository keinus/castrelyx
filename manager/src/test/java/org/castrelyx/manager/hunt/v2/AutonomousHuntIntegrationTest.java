package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.castrelyx.manager.hunt.v2.AutonomousAccountRecords.LINUX;
import static org.castrelyx.manager.hunt.v2.AutonomousAccountRecords.WINDOWS;

import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.castrelyx.manager.telemetry.CanonicalTelemetryRecord;
import org.castrelyx.manager.telemetry.ClickHouseClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@ActiveProfiles("autonomous-qa")
@SpringBootTest(properties = {
    "manager.crypto-key=12345678901234567890123456789012", "manager.hunt.priority-initial-delay-ms=250",
    "manager.hunt.priority-interval-ms=500", "manager.hunt.intel-feed-url=",
    "manager.incidents.dispatch-initial-delay-ms=100", "manager.incidents.dispatch-interval-ms=100"
})
@ContextConfiguration(initializers = AutonomousHuntIntegrationTest.FreshInstall.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@EnabledIfEnvironmentVariable(named = "HUNT_TEST_CLICKHOUSE_URL", matches = ".+")
class AutonomousHuntIntegrationTest {
  private static final UnattendedIncidentFixture FIXTURE = new UnattendedIncidentFixture();
  private static final String MARIA_BASE = System.getenv("HUNT_TEST_MARIADB_BASE_URL");
  @Autowired JdbcTemplate db;
  @Autowired ClickHouseClient writer;
  @Autowired PriorityHuntStore store;
  @Autowired SecurityIncidentInbox inbox;
  @Autowired HuntStorage storage;

  static class FreshInstall implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    @Override public void initialize(ConfigurableApplicationContext context) {
      // Apply the shipped hunt and recipient defaults independently of the operator's shell settings.
      context.getEnvironment().getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
    }
  }

  @DynamicPropertySource
  static void isolatedServices(DynamicPropertyRegistry properties) throws Exception {
    FIXTURE.configure(properties);
    if (MARIA_BASE == null) {
      properties.add("spring.datasource.url", () -> "jdbc:h2:mem:" + FIXTURE.database
          + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
      properties.add("spring.datasource.driver-class-name", () -> "org.h2.Driver");
      properties.add("spring.datasource.username", () -> "sa");
      properties.add("spring.datasource.password", () -> "");
    } else {
      mariaAdmin("CREATE DATABASE " + FIXTURE.database + " CHARACTER SET utf8mb4");
      properties.add("spring.datasource.url", () -> MARIA_BASE + "/" + FIXTURE.database);
      properties.add("spring.datasource.driver-class-name", () -> "org.mariadb.jdbc.Driver");
      properties.add("spring.datasource.username", () -> System.getenv("HUNT_TEST_MARIADB_USER"));
      properties.add("spring.datasource.password", () -> System.getenv("HUNT_TEST_MARIADB_PASSWORD"));
    }
  }

  @AfterAll
  static void closeServices() throws Exception {
    try {
      FIXTURE.close();
    } finally {
      if (MARIA_BASE != null) mariaAdmin("DROP DATABASE IF EXISTS " + FIXTURE.database);
    }
  }

  private static void mariaAdmin(String sql) throws Exception {
    try (var connection = DriverManager.getConnection(MARIA_BASE, System.getenv("HUNT_TEST_MARIADB_USER"),
        System.getenv("HUNT_TEST_MARIADB_PASSWORD")); var command = connection.createStatement()) {
      command.executeUpdate(sql);
    }
  }

  @Test
  void followsTwoAccountsFromFailedLoginsToOneReceiptEachWithoutAnOperator() throws Exception {
    Instant first = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(240);
    var records = new AutonomousAccountRecords(first);
    bind(LINUX, "LINUX_SERVER", first.minusSeconds(30));
    bind(WINDOWS, "WINDOWS_HOST", first.minusSeconds(30));
    assertUnattended();

    insertAndWaitForTwoCycles(records.logins());
    var candidates = accountCases();
    assertThat(candidates.keySet()).containsExactlyInAnyOrder(LINUX, WINDOWS);
    assertThat(candidates.values()).allSatisfy(item -> {
      assertThat(item.match().priority()).isEqualTo("P2");
      assertThat(item.match().evidence()).extracting(PriorityHunt.Evidence::kind)
          .containsExactly("auth.login.failure", "auth.login.failure", "auth.login.failure",
              "auth.login.failure", "auth.login.failure", "auth.login.success");
      assertThat(item.match().gaps()).isNotEmpty();
      assertThat(db.queryForList("""
          select actor from hunt_priority_followup_history
          where case_id=? and priority='P2' and checked_at is not null and window_from<window_end
            and decision_message<>'' and evidence_json is not null
          """, String.class, item.id())).containsOnly("Castrelyx").isNotEmpty();
    });
    assertThat(inbox.list(null, 10, 0).total()).isZero();
    assertThat(receipts()).isEmpty();

    insertAndWaitForTwoCycles(records.linuxSudoAndUnconfirmedConnection());
    assertThat(accountCases().values()).allSatisfy(item -> assertThat(item.match().priority()).isEqualTo("P2"));
    assertThat(receipts()).isEmpty();

    insertAndWaitForTwoCycles(records.linuxConnectionAndWindowsPrivilegeAssignment());
    var elevated = accountCases();
    assertThat(elevated.get(WINDOWS).match().priority()).isEqualTo("P2");
    assertThat(elevated.get(LINUX).id()).isEqualTo(candidates.get(LINUX).id());
    assertThat(elevated.get(LINUX).match().priority()).isEqualTo("P1");
    awaitReceipts(1);
    var linuxReceipt = receipts().getFirst();
    assertThat(inbox.detail(linuxReceipt.id()).summary().caseId()).isEqualTo(candidates.get(LINUX).id());

    insertAndWaitForTwoCycles(records.windowsGroupChangeWithOldSession());
    assertThat(accountCases().get(WINDOWS).match().priority()).isEqualTo("P2");
    assertThat(receipts()).containsExactly(linuxReceipt);

    insertAndWaitForTwoCycles(records.newWindowsSession());
    assertThat(accountCases().get(WINDOWS).match().priority()).isEqualTo("P2");
    assertThat(receipts()).containsExactly(linuxReceipt);

    insertAndWaitForTwoCycles(List.of(records.lateWindowsProcess()));
    var completed = accountCases();
    assertThat(completed.get(WINDOWS).id()).isEqualTo(candidates.get(WINDOWS).id());
    assertThat(completed.get(WINDOWS).match().priority()).isEqualTo("P1");
    awaitReceipts(2);
    var originalReceipts = receipts();
    assertThat(originalReceipts).contains(linuxReceipt);
    var page = inbox.list(null, 10, 0);
    assertThat(page.notificationChannel()).isEqualTo("CASTRELYX");
    assertThat(page.openCount()).isEqualTo(2);
    assertThat(page.items()).extracting(SecurityIncidentInbox.Summary::caseId)
        .containsExactlyInAnyOrder(candidates.get(LINUX).id(), candidates.get(WINDOWS).id());
    for (var item : page.items()) {
      var match = inbox.detail(item.id()).match();
      assertThat(match.attribution()).isEqualTo("CONFIRMED");
      assertThat(match.detectionKind()).isEqualTo("ACCOUNT_SEQUENCE");
      assertThat(match.evidence()).extracting(PriorityHunt.Evidence::kind)
          .contains("auth.login.failure", "auth.login.success", "process.network",
              LINUX.equals(item.assetUid()) ? "auth.privilege.sudo" : "account.privilege.add");
      if (WINDOWS.equals(item.assetUid())) {
        assertThat(match.evidence()).extracting(PriorityHunt.Evidence::kind).contains("process.start");
        assertThat(match.evidence().stream().filter(e -> e.kind().equals("auth.login.success"))).hasSize(2);
      }
      assertRawTimeline(first, match);
    }

    var replay = new ArrayList<>(records.logins());
    replay.addAll(records.linuxSudoAndUnconfirmedConnection());
    replay.addAll(records.linuxConnectionAndWindowsPrivilegeAssignment());
    replay.addAll(records.windowsGroupChangeWithOldSession());
    replay.addAll(records.newWindowsSession());
    replay.add(records.lateWindowsProcess());
    long beforeReplay = FIXTURE.rawRowCount();
    insertAndWaitForTwoCycles(replay);
    assertThat(FIXTURE.rawRowCount()).isEqualTo(beforeReplay + replay.size());
    assertThat(receipts()).containsExactlyElementsOf(originalReceipts);
    assertThat(inbox.list(null, 10, 0).items()).containsExactlyElementsOf(page.items());
    assertThat(accountCases().values()).extracting(PriorityHunt.Item::id)
        .containsExactlyInAnyOrder(candidates.get(LINUX).id(), candidates.get(WINDOWS).id());
    assertUnattended();
  }

  private void assertRawTimeline(Instant first, PriorityHunt.Match match) {
    var query = new HuntQuery(first.minusSeconds(1), Instant.now(), null, null, null, null, 20, null);
    assertThat(match.evidence()).extracting(PriorityHunt.Evidence::originId).doesNotHaveDuplicates();
    for (var evidence : match.evidence()) {
      var sql = new HuntSql(storage.database(), Map.of(), storage.materialized());
      var raw = storage.read(sql.event(query, Instant.now(), evidence.id()), "hunt-" + UUID.randomUUID() + "-event");
      assertThat(raw).as("source record for %s", evidence.id()).singleElement().satisfies(row -> {
          assertThat(row).containsEntry("source_type", "AGENT").containsEntry("source_id", evidence.source())
              .containsEntry("event_type", evidence.kind()).containsEntry("asset_uid", match.assetUid());
          assertThat(Instant.parse((String) row.get("at"))).isEqualTo(evidence.at());
      });
    }
  }

  private void insertAndWaitForTwoCycles(List<CanonicalTelemetryRecord> rows) {
    writer.insertCanonicalRecords(rows);
    Instant inserted = Instant.now();
    Instant firstCheckpoint = awaitNextCheckpoint(inserted);
    awaitNextCheckpoint(firstCheckpoint);
  }

  private Instant awaitNextCheckpoint(Instant after) {
    return await().atMost(Duration.ofSeconds(75)).until(() -> db.query(
        "select live_until from hunt_priority_windows where scope_id=?", (rs, n) -> rs.getTimestamp(1),
        PriorityHuntScheduler.ACCOUNT_SCOPE).stream().filter(java.util.Objects::nonNull).map(Timestamp::toInstant)
        .findFirst().orElse(Instant.EPOCH), observed -> observed.isAfter(after));
  }

  private Map<String, PriorityHunt.Item> accountCases() {
    return store.list(null).cases().stream().filter(i -> "ACCOUNT_SEQUENCE".equals(i.match().detectionKind()))
        .collect(Collectors.toMap(i -> i.match().assetUid(), Function.identity()));
  }

  private void bind(String asset, String type, Instant since) {
    db.update("insert into assets(asset_uid,name,asset_type) values(?,?,?)", asset, asset, type);
    db.update("insert into asset_source_bindings(asset_id,source_type,source_id,attributed_since)"
        + " select id,'AGENT',?,? from assets where asset_uid=?", asset, Timestamp.from(since), asset);
  }

  private void assertUnattended() {
    for (var query : List.of("select count(*) from user_sessions",
        "select count(*) from hunt_resources where kind='rule'", "select count(*) from hunt_rule_runtime",
        "select count(*) from hunt_query_jobs")) {
      assertThat(db.queryForObject(query, Integer.class)).as(query).isZero();
    }
  }

  private record Receipt(String id, String status, int attempts, Timestamp sentAt) {}

  private List<Receipt> receipts() {
    return db.query("select incident_id,status,attempts,sent_at from security_incident_notifications order by incident_id",
        (rs, n) -> new Receipt(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getTimestamp(4)));
  }

  private void awaitReceipts(int count) {
    // The initial requests must already exist at the second account checkpoint.
    assertThat(receipts()).hasSize(count);
    await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(receipts()).hasSize(count)
        .allSatisfy(receipt -> {
          assertThat(receipt.status()).isEqualTo("INBOX");
          assertThat(receipt.attempts()).isOne();
          assertThat(receipt.sentAt()).isNotNull();
        }));
  }
}
