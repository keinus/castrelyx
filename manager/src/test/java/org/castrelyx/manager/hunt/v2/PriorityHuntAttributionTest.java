package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class PriorityHuntAttributionTest {
  private static final Instant T = Instant.parse("2026-11-01T00:00:00Z");
  private JdbcTemplate db;
  private PriorityHuntAttribution attribution;

  @BeforeEach
  void schema() {
    var source = new DriverManagerDataSource(
        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    new ResourceDatabasePopulator(
        new ClassPathResource("db/migration/V1__Initial_manager_schema.sql"),
        new ClassPathResource("db/migration/V13__Agent_binding_validity.sql"),
        new ClassPathResource("db/migration/V16__Agent_binding_observations.sql"),
        new ClassPathResource("db/migration/V17__Agent_asset_history.sql")).execute(source);
    db = new JdbcTemplate(source);
    attribution = new PriorityHuntAttribution(db);
    db.update("""
        insert into assets (id,asset_uid,name,management_ip,asset_type) values
          (1,'owner-a','Owner A','10.0.0.99','LINUX_SERVER'),
          (2,'owner-b','Owner B','10.0.0.99','LINUX_SERVER'),
          (3,'router','Packet observer','10.0.0.8','ROUTER')
        """);
  }

  @AfterEach
  void close() {
    if (db != null) db.execute("shutdown");
  }

  @Test
  void picksOnlyTimeRelevantCandidatesAndNeverUsesInventoryIpOrObserverIdentity() {
    address("agent-a", 1, T, T.plusSeconds(30));
    address("agent-b", 2, T.plusSeconds(30), T.plusSeconds(60));
    var result = attribution.resolve(List.of(
        wire("10.0.0.8", null, T), wire("10.0.0.8", null, T.plusSeconds(30)),
        wire("10.0.0.8", null, T.plusSeconds(60)), wire("10.0.0.99", null, T)));

    assertThat(result).extracting(PriorityHunt.Match::attribution)
        .containsExactly("CANDIDATE", "CANDIDATE", "UNKNOWN", "UNKNOWN");
    assertThat(result).extracting(PriorityHunt.Match::candidateAssets)
        .containsExactly(List.of("owner-a"), List.of("owner-b"), List.of(), List.of());
    assertThat(result).allSatisfy(match -> {
      assertThat(match.assetUid()).isNull();
      assertThat(match.priority()).isEqualTo("P2");
    });
  }

  @Test
  void sharedOrContradictoryAddressRevokesWireProofButKeepsDirectAgentIdentity() {
    address("agent-a", 1, T, T.plusSeconds(60));
    address("agent-b", 2, T.plusSeconds(30), T.plusSeconds(60));
    var direct = match("10.0.0.8", "owner-a", T.plusSeconds(30), "process.network")
        .describe("IOC_OBSERVATION", "sha256", "hash", "CONFIRMED", List.of());
    var result = attribution.resolve(List.of(wire("10.0.0.8", "owner-a", T),
        wire("10.0.0.8", "owner-b", T), wire("10.0.0.8", "owner-a", T.plusSeconds(30)), direct));

    assertThat(result).extracting(PriorityHunt.Match::priority).containsExactly("P1", "P2", "P2", "P1");
    assertThat(result).extracting(PriorityHunt.Match::attribution)
        .containsExactly("CONFIRMED", "AMBIGUOUS", "AMBIGUOUS", "CONFIRMED");
    assertThat(result.get(2).candidateAssets()).containsExactly("owner-a", "owner-b");
    assertThat(result.get(2).assetUid()).isNull();
    assertThat(result.getLast()).isEqualTo(direct);
  }

  @Test
  void newDestinationCanSuggestAnAssetFromAddressHistoryWhileKeepingBehavioralPriority() {
    address("agent-a", 1, T, T.plusSeconds(60));
    var observed = wire("10.0.0.8", null, T)
        .describe("NEW_DESTINATION_PERIODIC", "ip", "9.9.9.9", "UNKNOWN", List.of());
    var found = attribution.resolve(List.of(observed)).getFirst();
    assertThat(found.attribution()).isEqualTo("CANDIDATE");
    assertThat(found.candidateAssets()).containsExactly("owner-a");
    assertThat(found.assetUid()).isNull();
    assertThat(found.priority()).isEqualTo("P2");
  }

  @Test
  void fetchesOnlyClosedNonemptyBindingIntervalsAndUsesHalfOpenBoundaries() {
    db.update("insert into hunt_agent_binding_history(source_id,asset_id,bound_at,until_at) values(?,?,?,?)",
        "a", 1, Timestamp.from(T), Timestamp.from(T.plusSeconds(20)));
    db.update("insert into hunt_agent_binding_history(source_id,asset_id,bound_at,until_at) values(?,?,?,?)",
        "a", 2, Timestamp.from(T.plusSeconds(21)), null);
    db.update("insert into hunt_agent_binding_history(source_id,asset_id,bound_at,until_at) values(?,?,?,?)",
        "b", 2, Timestamp.from(T.plusSeconds(12)), Timestamp.from(T.plusSeconds(12)));

    assertThat(attribution.historicalBindings(T.plusSeconds(20), T.plusSeconds(30))).isEmpty();
    var binding = attribution.historicalBindings(T, T.plusSeconds(30)).getFirst();
    assertThat(binding.assetUid()).isEqualTo("owner-a");
    assertThat(binding.applies(T)).isTrue();
    assertThat(binding.applies(T.plusSeconds(20))).isFalse();
  }

  private void address(String source, long asset, Instant first, Instant until) {
    db.update("""
        insert into hunt_agent_address_history(source_id, asset_id, ip_address, valid_from, valid_until)
        values (?, ?, '10.0.0.8', ?, ?)
        """, source, asset, Timestamp.from(first), Timestamp.from(until));
  }

  private static PriorityHunt.Match wire(String ip, String asset, Instant at) {
    return match(ip, asset, at, "zeek.conn");
  }

  private static PriorityHunt.Match match(String ip, String asset, Instant at, String kind) {
    return new PriorityHunt.Match("group", "case", asset, asset, ip, "9.9.9.9", "router",
        asset == null ? "P2" : "P1", asset == null ? "MEDIUM" : "HIGH", at, at, 1,
        List.of(), List.of(), List.of(new PriorityHunt.Evidence("e", "sensor", kind, at, "safe")));
  }
}
