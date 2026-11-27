package org.castrelyx.manager.telemetry;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.castrelyx.manager.alert.DefaultAlertRuleSeeder;
import org.castrelyx.manager.asset.Asset;
import org.castrelyx.manager.asset.AssetService;
import org.castrelyx.manager.asset.AssetSourceBinding;
import org.castrelyx.manager.asset.SourceType;
import org.castrelyx.manager.config.ManagerProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

@ActiveProfiles("test")
@SpringBootTest
class TelemetrySyncWorkerTest {
  @Autowired
  JdbcTemplate jdbcTemplate;

  @Autowired
  AssetService assetService;

  @Autowired
  TelemetryNormalizer normalizer;

  @Autowired
  DefaultAlertRuleSeeder alertRuleSeeder;

  FakeClickHouseClient clickHouseClient;

  @BeforeEach
  void cleanTables() {
    jdbcTemplate.update("delete from alert_instances");
    jdbcTemplate.update("delete from alert_rules");
    jdbcTemplate.update("delete from sync_cursors");
    jdbcTemplate.update("delete from asset_merge_candidates");
    jdbcTemplate.update("delete from hunt_agent_address_history");
    jdbcTemplate.update("delete from hunt_agent_binding_history");
    jdbcTemplate.update("delete from hunt_agent_interface_observations");
    jdbcTemplate.update("delete from agent_binding_observations");
    jdbcTemplate.update("delete from asset_source_bindings");
    jdbcTemplate.update("delete from assets");
    alertRuleSeeder.seed();
    clickHouseClient = new FakeClickHouseClient();
  }

  @Test
  void syncOnceKeepsCanonicalOwnershipInLogparserAndSyncsObservedAgents() {
    clickHouseClient.observedSources.add(new ClickHouseClient.ObservedAgentSource(
        "agent-01",
        Instant.parse("2026-06-09T10:00:00Z"),
        """
            {"asset_uid":"agent-01","hostname":"app-01","management_ip":"10.1.0.10","asset_type":"LINUX_SERVER"}
            """));
    TelemetrySyncWorker worker = new TelemetrySyncWorker(clickHouseClient, normalizer, assetService, jdbcTemplate);
    Map<String, Object> result = worker.syncOnce();

    assertThat(result)
        .containsEntry("owner", "logparser")
        .containsEntry("rawRows", 0)
        .containsEntry("canonicalRows", 0)
        .containsEntry("observedAgents", 1);
    assertThat(clickHouseClient.schemaEnsured).isTrue();
    assertThat(clickHouseClient.rawFetchCalls).isZero();
    assertThat(clickHouseClient.canonicalInsertCalls).isZero();

    Asset agentAsset = assetService.listAssets().stream()
        .filter(asset -> asset.assetUid().equals("agent-01"))
        .findFirst()
        .orElseThrow();
    assertThat(agentAsset.name()).isEqualTo("app-01");
    List<AssetSourceBinding> sources = assetService.sources(agentAsset.id());
    assertThat(sources).extracting(AssetSourceBinding::sourceType).contains(SourceType.AGENT);
    assertThat(sources).extracting(AssetSourceBinding::sourceKey).contains("transformed-agent");
    Integer cursorCount = jdbcTemplate.queryForObject("select count(*) from sync_cursors", Integer.class);
    assertThat(cursorCount).isZero();
  }

  @Test
  void syncObservedAgentsAcceptsLegacyNestedIdentityPayload() {
    clickHouseClient.observedSources.add(new ClickHouseClient.ObservedAgentSource(
        "nas",
        Instant.parse("2026-06-11T12:00:00Z"),
        """
            {"additionalAttributes":{"payload":{"asset_uid":"nas","hostname":"nas-01","management_ip":"10.1.0.20","asset_type":"LINUX_SERVER"}}}
            """));

    TelemetrySyncWorker worker = new TelemetrySyncWorker(clickHouseClient, normalizer, assetService, jdbcTemplate);
    Map<String, Object> result = worker.syncObservedAgents();

    assertThat(result).containsEntry("agents", 1);

    Asset agentAsset = assetService.listAssets().stream()
        .filter(asset -> asset.assetUid().equals("nas"))
        .findFirst()
        .orElseThrow();
    assertThat(agentAsset.name()).isEqualTo("nas-01");
    assertThat(assetService.sources(agentAsset.id()))
        .extracting(AssetSourceBinding::sourceId)
        .contains("nas");
  }

  @Test
  void syncObservedAgentsRestartsAttributionOnlyWhenOwnershipChanges() {
    var worker = new TelemetrySyncWorker(clickHouseClient, normalizer, assetService, jdbcTemplate);
    Instant oldOwnership = Instant.parse("2026-06-09T10:00:00.123Z");
    Instant firstObservation = oldOwnership.plusSeconds(1);
    observeAgent("first-host", firstObservation);
    Instant beforeInitialBinding = Instant.now().minusMillis(1);
    worker.syncObservedAgents();
    assertThat(bindingAttribution()).isBetween(beforeInitialBinding, Instant.now().plusMillis(1));
    jdbcTemplate.update("update asset_source_bindings set attributed_since=? where source_id='owned-agent'",
        Timestamp.from(oldOwnership));

    worker.syncObservedAgents();
    assertThat(bindingAttribution()).isEqualTo(oldOwnership);

    Instant beforeChange = Instant.now().minusMillis(1);
    observeAgent("new-host", firstObservation.plusMillis(1));
    worker.syncObservedAgents();
    Instant newOwnership = bindingAttribution();
    assertThat(newOwnership).isBetween(beforeChange, Instant.now().plusMillis(1));
    assertThat(jdbcTemplate.queryForObject("""
        select a.asset_uid from asset_source_bindings b join assets a on a.id=b.asset_id
        where b.source_id='owned-agent'
        """, String.class)).isEqualTo("new-host");

    worker.syncObservedAgents();
    assertThat(bindingAttribution()).isEqualTo(newOwnership);
  }

  @Test
  void newerIdentityWinsAndOlderSnapshotsCannotReassignItsBinding() {
    var worker = new TelemetrySyncWorker(clickHouseClient, normalizer, assetService, jdbcTemplate);
    var first = Instant.parse("2026-06-09T09:59:00.123Z");
    var latest = first.plusMillis(1);
    clickHouseClient.observedSources.add(identity("new-host", latest));
    clickHouseClient.observedSources.add(identity("old-host", first));
    worker.syncObservedAgents();

    assertThat(bindingOwner()).isEqualTo("new-host");
    var confirmed = bindingAttribution();
    clickHouseClient.observedSources.removeFirst();
    worker.syncObservedAgents();

    assertThat(bindingOwner()).isEqualTo("new-host");
    assertThat(bindingAttribution()).isEqualTo(confirmed);
  }

  @Test
  void conflictingIdentityBlocksAttributionUntilANewerUniqueObservation() {
    var worker = new TelemetrySyncWorker(clickHouseClient, normalizer, assetService, jdbcTemplate);
    var first = Instant.parse("2026-06-09T09:59:00.123Z");
    clickHouseClient.observedSources.add(identity("first-host", first));
    worker.syncObservedAgents();
    jdbcTemplate.update("update asset_source_bindings set attributed_since=? where source_id='owned-agent'",
        Timestamp.from(first));
    var conflictAt = first.plusMillis(1);
    clickHouseClient.observedSources.clear();
    clickHouseClient.observedSources.add(identity("first-host", conflictAt));
    clickHouseClient.observedSources.add(identity("competing-host", conflictAt));
    worker.syncObservedAgents();

    assertThat(bindingOwner()).isEqualTo("first-host");
    assertThat(bindingAttribution()).isEqualTo(first);
    assertThat(bindingConflicted()).isTrue();
    clickHouseClient.observedSources.removeLast();
    worker.syncObservedAgents();
    assertThat(bindingConflicted()).isTrue();

    clickHouseClient.observedSources.clear();
    clickHouseClient.observedSources.add(identity("first-host", conflictAt.plusMillis(1)));
    worker.syncObservedAgents();

    assertThat(bindingConflicted()).isFalse();
    assertThat(bindingOwner()).isEqualTo("first-host");
    assertThat(bindingAttribution()).isAfter(first);
  }

  @Test
  void equalTimeCompetingOwnerAcrossPollsQuarantinesTheExistingBinding() {
    var worker = new TelemetrySyncWorker(clickHouseClient, normalizer, assetService, jdbcTemplate);
    var first = Instant.parse("2026-06-09T09:59:00.123Z");
    clickHouseClient.observedSources.add(identity("first-host", first));
    worker.syncObservedAgents();
    var attributed = bindingAttribution();
    clickHouseClient.observedSources.clear();
    clickHouseClient.observedSources.add(identity("competing-host", first));
    worker.syncObservedAgents();

    assertThat(bindingOwner()).isEqualTo("first-host");
    assertThat(bindingAttribution()).isEqualTo(attributed);
    assertThat(bindingConflicted()).isTrue();
  }

  @Test
  void firstConflictingObservationCreatesNoAgentBindingAndLeavesOtherKindsAlone() {
    var router = assetService.upsertObservedAsset("router", "Router", org.castrelyx.manager.asset.AssetType.ROUTER, null);
    var routerBinding = assetService.bindSource(router.id(), SourceType.SECURITY_ROUTER, "owned-agent", "syslog-tls", 100);
    var worker = new TelemetrySyncWorker(clickHouseClient, normalizer, assetService, jdbcTemplate);
    clickHouseClient.observedSources.add(new ClickHouseClient.ObservedAgentSource("owned-agent",
        Instant.parse("2026-06-09T09:59:00.123Z"), null, "ambiguous-owner", true));

    assertThat(worker.syncObservedAgents()).containsEntry("agents", 0);

    assertThat(bindingConflicted()).isTrue();
    assertThat(assetService.sources(router.id())).containsExactly(routerBinding);
    assertThat(assetService.listAssets()).containsExactly(router);
  }

  @Test
  void tracksAuthenticatedAddressChangesInEventTimeAndRejectsStaleOrConflictingReports() {
    var worker = new TelemetrySyncWorker(clickHouseClient, normalizer, assetService, jdbcTemplate);
    var first = Instant.parse("2026-06-09T09:59:00.123Z");
    var changed = first.plusSeconds(600);
    var conflict = changed.plusSeconds(1);
    observeAddress(worker, "first-host", "10.24.0.1", first);
    observeAddress(worker, "first-host", "10.24.0.2", changed);
    observeAddress(worker, "first-host", "10.24.0.99", first.plusSeconds(1));
    observeAddress(worker, "first-host", "10.24.0.2", conflict);
    observeAddress(worker, "first-host", "10.24.0.3", conflict);
    observeAddress(worker, "first-host", "10.24.0.3", conflict);
    observeAddress(worker, "first-host", "not-an-address", conflict.plusSeconds(1));

    var history = jdbcTemplate.query("""
        select ip_address,valid_from,valid_until from hunt_agent_address_history
        where source_id='owned-agent' order by valid_from
        """, (row, n) -> List.of(row.getString("ip_address"), row.getTimestamp("valid_from").toInstant(),
        row.getTimestamp("valid_until").toInstant()));
    assertThat(history).containsExactly(List.of("10.24.0.1", first, changed),
        List.of("10.24.0.2", changed, conflict));
    assertThat(bindingOwner()).isEqualTo("first-host");
  }

  @Test
  void reassigningASourceKeepsItsPriorConfirmedHistoricalInterval() {
    var worker = new TelemetrySyncWorker(clickHouseClient, normalizer, assetService, jdbcTemplate);
    Instant first = Instant.now().minusSeconds(10);
    observeAddress(worker, "old-host", "10.24.0.1", first);
    var confirmed = bindingAttribution();
    var change = confirmed.plusMillis(10);
    observeAddress(worker, "new-host", "10.24.0.2", change);

    var previous = jdbcTemplate.queryForObject("""
        select a.asset_uid,b.bound_at,b.until_at
        from hunt_agent_binding_history b join assets a on b.asset_id=a.id
        where b.source_id='owned-agent' and b.until_at is not null
        """, (row, n) -> List.of(row.getString("asset_uid"), row.getTimestamp("bound_at").toInstant(),
        row.getTimestamp("until_at").toInstant()));
    assertThat(previous).containsExactly("old-host", confirmed, change);
    assertThat(bindingAttribution()).isAfterOrEqualTo(change);
  }

  private void observeAddress(TelemetrySyncWorker worker, String assetUid, String ip, Instant at) {
    clickHouseClient.observedSources.clear();
    clickHouseClient.observedSources.add(new ClickHouseClient.ObservedAgentSource("owned-agent", at, """
        {"asset_uid":"%s","management_ip":"%s","asset_type":"LINUX_SERVER"}
        """.formatted(assetUid, ip)));
    worker.syncObservedAgents();
  }

  @Test
  void interfaceSnapshotsTrackIndividualAddressesAndDoNotEraseOtherAdapters() {
    var worker = new TelemetrySyncWorker(clickHouseClient, normalizer, assetService, jdbcTemplate);
    observeAddress(worker, "managed", "10.0.0.1", Instant.now().minusSeconds(30));
    Instant first = bindingAttribution().plusMillis(1);
    clickHouseClient.interfaces.add(iface("eth0", first, "up", "\"10.0.1.3/24\", \"fe80::1/64\", \"10.0.1.4/24\""));
    clickHouseClient.interfaces.add(iface("eth1", first, "up", "\"10.0.2.3/24\""));
    clickHouseClient.interfaces.add(new ClickHouseClient.ObservedAgentInterface("owned-agent", "other-owner",
        "eth2", first, "{\"oper_status\":\"up\",\"addresses\":[\"10.0.3.3/24\"]}", false));
    worker.syncObservedAgents();
    clickHouseClient.interfaces.clear();
    clickHouseClient.interfaces.add(iface("eth0", first.plusMillis(1), "down", ""));
    worker.syncObservedAgents();
    clickHouseClient.interfaces.clear();
    clickHouseClient.interfaces.add(iface("eth0", first, "up", "\"10.0.1.99/24\""));
    worker.syncObservedAgents();

    var active = jdbcTemplate.queryForList("""
        select ip_address from hunt_agent_address_history where valid_until>? order by ip_address
        """, String.class, Timestamp.from(first.plusMillis(1)));
    assertThat(active).containsExactly("10.0.0.1", "10.0.2.3");
    var historical = jdbcTemplate.queryForList("""
        select ip_address from hunt_agent_address_history where valid_until=? order by ip_address
        """, String.class, Timestamp.from(first.plusMillis(1)));
    assertThat(historical).containsExactly("10.0.1.3", "10.0.1.4");
  }

  private static ClickHouseClient.ObservedAgentInterface iface(String name, Instant at, String status, String addresses) {
    return new ClickHouseClient.ObservedAgentInterface("owned-agent", "managed", name, at,
        """
        {"oper_status":"%s","addresses":[%s]}
        """.formatted(status, addresses), false);
  }

  private void observeAgent(String assetUid, Instant observedAt) {
    clickHouseClient.observedSources.clear();
    clickHouseClient.observedSources.add(identity(assetUid, observedAt));
  }

  private ClickHouseClient.ObservedAgentSource identity(String assetUid, Instant observedAt) {
    return new ClickHouseClient.ObservedAgentSource(
        "owned-agent", observedAt, """
            {"asset_uid":"%s","asset_type":"LINUX_SERVER"}
            """.formatted(assetUid));
  }

  private Instant bindingAttribution() {
    return jdbcTemplate.queryForObject(
        "select attributed_since from asset_source_bindings where source_id='owned-agent'", Timestamp.class)
        .toInstant();
  }

  private String bindingOwner() {
    return jdbcTemplate.queryForObject("""
        select a.asset_uid from asset_source_bindings b join assets a on a.id=b.asset_id
        where b.source_id='owned-agent' and b.source_type='AGENT' and b.source_key='transformed-agent'
        """, String.class);
  }

  private boolean bindingConflicted() {
    return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
        "select conflicted from agent_binding_observations where source_id='owned-agent'", Boolean.class));
  }

  private static class FakeClickHouseClient extends ClickHouseClient {
    final List<ObservedAgentSource> observedSources = new ArrayList<>();
    final List<ObservedAgentInterface> interfaces = new ArrayList<>();
    boolean schemaEnsured;
    int rawFetchCalls;
    int canonicalInsertCalls;

    FakeClickHouseClient() {
      super(new ManagerProperties(
          "12345678901234567890123456789012",
          "http://localhost:8780",
          new ManagerProperties.ClickHouse("http://localhost:18123", "castrelyx", "default", "", "castrelyx_agent_events")),
          RestClient.builder());
    }

    @Override
    public void ensureCanonicalTables() {
      schemaEnsured = true;
    }

    @Override
    public List<RawTelemetryRow> fetchRawTelemetryRows(String cursorValue, int limit) {
      rawFetchCalls++;
      return List.of();
    }

    @Override
    public void insertCanonicalRecords(List<CanonicalTelemetryRecord> records) {
      canonicalInsertCalls++;
    }

    @Override
    public List<ObservedAgentSource> fetchObservedAgentSources() {
      return observedSources;
    }

    @Override
    public List<ObservedAgentInterface> fetchObservedAgentInterfaces() {
      return interfaces;
    }
  }
}
