package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class PriorityHuntAlertContextTest {
  private static final Instant START = Instant.parse("2026-10-01T12:00:00Z");
  private static final Instant END = START.plusSeconds(60);
  private JdbcTemplate db;
  private PriorityHuntAlertContext context;

  @BeforeEach
  void createDatabase() {
    var dataSource = new DriverManagerDataSource(
        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    new ResourceDatabasePopulator(
        new ClassPathResource("db/migration/V1__Initial_manager_schema.sql")).execute(dataSource);
    db = new JdbcTemplate(dataSource);
    db.execute("alter table alert_instances add column origin_id varchar(240)");
    context = new PriorityHuntAlertContext(db);
    db.update("insert into assets (id, asset_uid, name, asset_type) values "
        + "(1,'affected-a','Affected A','endpoint'),(2,'observer-a','Observer A','router'),"
        + "(3,'affected-b','Affected B','endpoint')");
    db.update("insert into alert_rules (id,name,rule_type,severity,expression_json) values "
        + "(1,'unsafe-rule-name','interface_down','WARNING','{}'),"
        + "(2,'unsafe-rule-name','unapproved-rule','INFO','{}'),"
        + "(3,'same-audit-data','hunt','CRITICAL','{}')");
  }

  @AfterEach
  void closeDatabase() {
    if (db != null) db.execute("shutdown");
  }

  @Test
  void attachesOnlyOverlappingAlertsForThePositivelyAttributedAsset() {
    insert(1, 1L, 1, "INFO", "RESOLVED", "metric-info", START.minusSeconds(10), START);
    insert(2, 1L, 1, "WARNING", "ACKNOWLEDGED", "metric-warning", END, END.plusSeconds(10));
    insert(3, 1L, 2, "CRITICAL", "ACTIVE", "metric-critical", START, END);
    insert(4, 2L, 1, "CRITICAL", "ACTIVE", "observer-alert", START, END);
    insert(5, 3L, 1, "CRITICAL", "ACTIVE", "other-asset-alert", START, END);
    insert(6, null, 1, "CRITICAL", "ACTIVE", "unattributed-alert", START, END);
    insert(7, 1L, 1, "CRITICAL", "ACTIVE", "stale-alert", START.minusSeconds(10), START.minusSeconds(1));
    insert(8, 1L, 1, "CRITICAL", "MERGED", "merged-alert", START, END);
    insert(9, 1L, 1, "CRITICAL", "ACTIVE", "outside-alert", END.plusSeconds(1), END.plusSeconds(10));
    insert(10, 1L, 3, "CRITICAL", "ACTIVE", "already-counted-audit-data", START, END);

    var original = match("affected-a", START, END);
    var ambiguous = match(null, START, END);
    var differentSpan = match("affected-a", END.plusSeconds(20), END.plusSeconds(40));
    var otherAsset = match("affected-b", START, END);
    var enriched = context.enrich(List.of(original, ambiguous, differentSpan, otherAsset));

    assertThat(enriched.get(0)).usingRecursiveComparison().ignoringFields("evidence").isEqualTo(original);
    assertThat(enriched.get(0).evidence()).extracting(PriorityHunt.Evidence::id)
        .containsExactlyInAnyOrder("audit-a", "alert:1", "alert:2", "alert:3");
    assertThat(enriched.get(1)).isEqualTo(ambiguous);
    assertThat(enriched.get(2)).isEqualTo(differentSpan);
    assertThat(enriched.get(3).evidence()).extracting(PriorityHunt.Evidence::id)
        .containsExactlyInAnyOrder("audit-a", "alert:5");
    assertThat(enriched.get(0).evidence().stream().filter(e -> "MANAGER_ALERT".equals(e.source())))
        .allSatisfy(e -> assertThat(e.kind()).isEqualTo("OPERATIONAL_ALERT"))
        .extracting(PriorityHunt.Evidence::summary)
        .containsExactlyInAnyOrder("INFO · 인터페이스 중단", "WARNING · 인터페이스 중단", "CRITICAL · 운영 경보");
  }

  @Test
  void storesOneSafeSummaryForEquivalentAlertInstancesAcrossRepeatedEnrichment() {
    insert(11, 1L, 1, "CRITICAL", "ACTIVE", "same-state", START, END);
    insert(12, 1L, 1, "CRITICAL", "ACTIVE", "same-state", START, END);

    var once = context.enrich(List.of(match("affected-a", START, END)));
    assertThat(context.enrich(once)).isEqualTo(once);
    assertThat(once.getFirst().evidence()).extracting(PriorityHunt.Evidence::id)
        .containsExactly("audit-a", "alert:11");
    assertThat(once.getFirst().evidence().getLast().summary())
        .doesNotContain("unsafe", "sensitive");
  }

  @Test
  void fiveRulesFromTheSameRecordedOriginYieldOneDerivedReceipt() {
    for (int i = 1; i <= 5; i++) {
      insert(i, 1L, i % 2 + 1, "WARNING", "ACTIVE", "rule-" + i, START.plusSeconds(i), END);
      db.update("update alert_instances set origin_id='agent:raw-parent' where id=?", i);
    }
    var proof = context.enrich(List.of(match("affected-a", START, END))).getFirst().evidence();
    assertThat(proof).hasSize(2);
    assertThat(proof.getLast().relation()).isEqualTo("DERIVED");
    assertThat(proof.getLast().originId()).isEqualTo("agent:raw-parent");
  }

  @Test
  void reportsTruncationOnlyForTheAffectedMatch() {
    for (long id = 1; id <= 9; id++) {
      insert(id, 1L, 1, "INFO", "ACTIVE", "unique-" + id, START, END);
    }
    var original = match("affected-a", START, END);
    var otherAsset = match("affected-b", START, END);

    var enriched = context.enrich(List.of(original, otherAsset));

    assertThat(enriched.getFirst().evidence()).hasSize(9);
    assertThat(enriched.getFirst().gaps()).contains("경보 근거는 사례별 최대 8건까지 표시됩니다.");
    assertThat(enriched.getLast()).isEqualTo(otherAsset);
  }

  @Test
  void retainsEachCasesTimeWindowAcrossQueryBatches() {
    insert(1, 1L, 1, "INFO", "ACTIVE", "first-window", START, START);
    insert(2, 1L, 1, "INFO", "ACTIVE", "second-window", END, END);
    var matches = IntStream.range(0, 70)
        .mapToObj(index -> index % 2 == 0 ? match("affected-a", START, START) : match("affected-a", END, END))
        .toList();

    var enriched = context.enrich(matches);

    assertThat(enriched).hasSize(matches.size());
    for (int index = 0; index < enriched.size(); index++) {
      assertThat(enriched.get(index).evidence()).extracting(PriorityHunt.Evidence::id)
          .containsExactly("audit-a", index % 2 == 0 ? "alert:1" : "alert:2");
    }
  }

  private static PriorityHunt.Match match(String assetUid, Instant first, Instant last) {
    return new PriorityHunt.Match("fixture-group", "fixture-title", assetUid, "fixture asset",
        "10.0.0.1", "10.0.0.2", "observer-a", "P2", "MEDIUM", first, last,
        1, List.of("network audit"), List.of(),
        List.of(new PriorityHunt.Evidence("audit-a", "AUDIT", "FLOW", first, "Audit record")),
        List.of("raw-flow"));
  }

  private void insert(long id, Long asset, long rule, String severity, String status, String state,
      Instant first, Instant last) {
    db.update("""
        insert into alert_instances
          (id,rule_id,asset_id,severity,status,title,detail,state_key,first_seen_at,last_seen_at)
        values (?,?,?,?,?,'unsafe-title','sensitive-command',?,?,?)
        """, id, rule, asset, severity, status, state, Timestamp.from(first), Timestamp.from(last));
  }
}
