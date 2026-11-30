package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.castrelyx.manager.asset.AssetService;
import org.castrelyx.manager.asset.AssetType;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Evidence;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Match;
import org.castrelyx.manager.hunt.v2.PriorityHuntBindingConflicts.Interval;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("test")
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:explicit-agent-conflicts;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
class PriorityHuntBindingConflictsTest {
  @Autowired AssetService assets;
  @Autowired PriorityHuntBindingConflicts conflicts;
  @Autowired PriorityHuntStore store;
  @Autowired JdbcTemplate db;
  @Autowired ObjectMapper json;

  @Test void migrationStartsAnExistingConflictAtItsLastRecordedIdentityObservation() {
    Instant at = Instant.parse("2026-11-01T13:00:00Z");
    var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    var legacy = new JdbcTemplate(source);
    try {
      new ResourceDatabasePopulator(new ClassPathResource("db/migration/V16__Agent_binding_observations.sql")).execute(source);
      legacy.update("insert into agent_binding_observations(source_id,observed_at,conflicted) values(?,?,?),(?,?,?)",
          "disputed", Timestamp.from(at), true, "healthy", Timestamp.from(at), false);
      new ResourceDatabasePopulator(new ClassPathResource("db/migration/V27__Authenticated_agent_binding_conflicts.sql")).execute(source);
      var migrated = new PriorityHuntBindingConflicts(legacy, json);
      assertThat(migrated.activeDuring(at.minusSeconds(5), at)).isEmpty();
      assertThat(migrated.activeDuring(at, at.plusSeconds(5))).containsExactly(new Interval("disputed", at, null));
    } finally {
      legacy.execute("shutdown");
    }
  }

  @Test void authenticConflictingIdentitiesCreateOnlyTheirActualHalfOpenIntervals() {
    Instant start = Instant.now().minusSeconds(300).truncatedTo(ChronoUnit.MILLIS);
    String source = "identity-sensor";
    observe(source, "owner-a", start);
    observe(source, "owner-b", start);
    assertThat(conflicts.activeDuring(start.minusSeconds(1), start)).isEmpty();
    assertThat(conflicts.activeDuring(start, start.plusSeconds(5))).containsExactly(new Interval(source, start, null));
    assets.observeAgentBinding(source, start.plusSeconds(5), null, "", AssetType.LINUX_SERVER, null, true, true);
    observe(source, "owner-a", start.plusSeconds(10));
    observe(source, "older", start.plusSeconds(3));
    assertThat(conflicts.activeDuring(start, start.plusSeconds(12)))
        .containsExactly(new Interval(source, start, start.plusSeconds(10)));
    assertThat(conflicts.activeDuring(start.plusSeconds(10), start.plusSeconds(12))).isEmpty();
  }

  @Test void onlyDirectAgentReceiptsWithinTheConflictCorrectTheExistingIncident() {
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    Instant start = now.minus(4, ChronoUnit.HOURS);
    String endpoint = "process-sensor", router = "wire-sensor";
    Match original = network("old-accounted", router, endpoint, start);
    Match unrelated = network("same-router-name", router, "other-agent", start);
    Match after = network("after-identity-cleared", router, endpoint, start.plusSeconds(5));
    store.publish(now.minusSeconds(10), new PriorityHunt.Scan("READY", "원본", List.of(original, unrelated, after)));
    String caseId = store.list(null).cases().stream().filter(c -> c.match().groupKey().equals(original.groupKey()))
        .findFirst().orElseThrow().id();
    observe(endpoint, "first-owner", start);
    observe(endpoint, "other-owner", start);
    observe(endpoint, "first-owner", start.plusSeconds(5));
    var intervals = conflicts.activeDuring(start.minusSeconds(1), now);
    var historical = conflicts.previouslyConfirmed(intervals, now);
    assertThat(historical).extracting(Match::groupKey).containsExactly(original.groupKey());
    assertThat(conflicts.assess(unrelated, List.of(new Interval(router, start, null)))).isEqualTo(unrelated);
    assertThat(conflicts.assess(after, intervals)).isEqualTo(after);
    var corrected = conflicts.assess(historical.getFirst(), intervals);
    assertThat(corrected.priority()).isEqualTo("P2");
    assertThat(corrected.assetUid()).isNull();
    assertThat(corrected.attribution()).isEqualTo("AMBIGUOUS");
    assertThat(corrected.candidateAssets()).contains("first-owner");
    store.publish(now, new PriorityHunt.Scan("PARTIAL", "귀속 재검토", List.of(corrected)));
    assertThat(store.list(null).cases()).filteredOn(c -> c.id().equals(caseId)).singleElement()
        .satisfies(c -> assertThat(c.match().attribution()).isEqualTo("AMBIGUOUS"));
  }

  @Test void sourceConflictDisputesEvenAnUnboundAccountWithoutPromotingItsObservation() {
    Instant at = Instant.parse("2026-11-01T13:00:00Z");
    var evidence = new Evidence("login", "endpoint", "auth.login.failure", at, "인증 실패");
    var match = new Match("unbound", "계정 관측", null, null, null, null, "endpoint", "P3", "LOW",
        at, at, 1, List.of(), List.of(), List.of(evidence)).describe("ACCOUNT_SEQUENCE", "account", "alice", "UNKNOWN", List.of());
    var result = conflicts.assess(match, List.of(new Interval("endpoint", at, null)));
    assertThat(result.priority()).isEqualTo("P3");
    assertThat(result.attribution()).isEqualTo("AMBIGUOUS");
    var context = match.withEvidence(List.of(new Evidence("host", "endpoint", "process.network", at,
        "같은 호스트 참고", "CONTEXT", "reference")), List.of());
    assertThat(conflicts.assess(context, List.of(new Interval("endpoint", at, null)))).isEqualTo(context);
  }

  @Test void historicalReviewPagesPastUnrelatedCasesAndRetriesAnUnpublishedCorrection() throws Exception {
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS), at = now.minus(9, ChronoUnit.DAYS);
    String source = "paged-source";
    observe(source, "paged-owner-a", at);
    observe(source, "paged-owner-b", at);
    observe(source, "paged-owner-a", at.plusSeconds(2));
    for (int i = 0; i < 65; i++) {
      String key = "page-%03d".formatted(i);
      Match match = network(key, "independent-router", i == 64 ? source : "unrelated-agent", at);
      db.update("""
          insert into hunt_priority_cases(id,group_key,first_seen_at,last_seen_at,priority,match_json,flow_ids_json)
          values(?,?,?,?,'P1',?,?)
          """, key, key, Timestamp.from(at), Timestamp.from(at), json.writeValueAsString(match), json.writeValueAsString(match.flowIds()));
    }
    var intervals = conflicts.activeDuring(at.minusSeconds(1), at.plusSeconds(3));
    List<Match> result = List.of();
    for (int tick = 0; tick < 8 && result.isEmpty(); tick++)
      result = conflicts.previouslyConfirmed(intervals, now.plusSeconds(tick));
    assertThat(result).extracting(Match::groupKey).containsExactly("page-064");
    assertThat(conflicts.previouslyConfirmed(intervals, now.plusSeconds(9)))
        .extracting(Match::groupKey).containsExactly("page-064");
  }

  private void observe(String source, String owner, Instant at) {
    assets.observeAgentBinding(source, at, owner, owner, AssetType.LINUX_SERVER, null, false, false);
  }

  private static Match network(String key, String router, String endpoint, Instant at) {
    var flow = new Evidence("flow-" + key, router, "zeek.conn", at, "Router 연결");
    var process = new Evidence("process-" + key, endpoint, "process.network", at, "직접 대조한 소켓");
    return new Match(key, "주기적인 외부 연결", "first-owner", "First", "10.1.1.4", "93.184.216.34", router,
        "P1", "HIGH", at, at, 1, List.of(), List.of(), List.of(flow, process), List.of(flow.id()));
  }
}
