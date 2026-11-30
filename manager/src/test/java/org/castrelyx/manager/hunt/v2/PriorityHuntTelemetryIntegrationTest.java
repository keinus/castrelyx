package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.castrelyx.manager.config.ManagerProperties;
import org.castrelyx.manager.telemetry.CanonicalTelemetrySchema;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "HUNT_TEST_CLICKHOUSE_URL", matches = ".+")
class PriorityHuntTelemetryIntegrationTest {
  private final String endpoint = System.getenv("HUNT_TEST_CLICKHOUSE_URL");
  private final String database = "hunt_priority_test_" + UUID.randomUUID().toString().replace("-", "");
  private final ObjectMapper json = new ObjectMapper();
  private final Instant end = Instant.now().truncatedTo(ChronoUnit.MILLIS).minusSeconds(1);
  private final HuntStorage storage = new HuntStorage(
      new ManagerProperties("test", "http://localhost",
          new ManagerProperties.ClickHouse(endpoint, database, "huntqa", "huntqa-local-only", "qa_agent_receipts")), json);
  private final PriorityHuntTelemetry reader = new PriorityHuntTelemetry(storage);

  @BeforeEach
  void setup() throws Exception {
    execute("CREATE DATABASE " + database);
    execute(CanonicalTelemetrySchema.createEvents(database));
  }

  @AfterEach
  void cleanup() throws Exception {
    execute("DROP DATABASE IF EXISTS " + database);
  }

  @Test
  void projectsCanonicalEvidenceInBothSchemasAndKeepsCoverageIndependentOfDestination() throws Exception {
    String destination = "2001:db8::51";
    var conn = Map.of("event_id", "router-event-1", "raw", Map.of("data", Map.of(
        "id.orig_h", "2001:db8::10", "id.resp_h", destination, "id.orig_p", 51001,
        "id.resp_p", 443, "proto", "tcp", "uid", "uid-1", "conn_state", "SF",
        "orig_bytes", 31, "resp_bytes", 145, "local_orig", true)));
    insert(-40, "router-1", "SECURITY_ROUTER", "sensor-1", "zeek.conn", conn);
    insert(-40, "router-1", "SECURITY_ROUTER", "sensor-1", "zeek.conn", conn);
    insert(-40, "router-2", "SECURITY_ROUTER", "sensor-2", "zeek.conn", conn);
    insert(-40, "host", "AGENT", "forged", "zeek.conn", conn);
    var proc = Map.of("event_id", 3, "dedup_key", "record-1", "message", "private display text",
        "fields", Map.of("SourceIp", "2001:db8::10", "DestinationIp", destination, "SourcePort", "51001",
            "DestinationPort", "443", "Protocol", "TCP", "Image", "C:\\app.exe",
            "ProcessGuid", "{abc}", "CommandLine", "private arguments"));
    insert(-38, "host", "AGENT", "agent-1", "process.network", proc);
    insert(-10, "host", "AGENT", "agent-1", "process.start", Map.of());
    insert(-5, "router-1", "SECURITY_ROUTER", "sensor-1", "zeek.conn", Map.of("event_id", "other", "dest_ip", "192.0.2.5"));
    var late = new HashMap<String, Object>(conn);
    late.put("event_id", "late");
    late.put("stored_at", end.plusSeconds(10).toString());
    insert(-3, "router-1", "SECURITY_ROUTER", "sensor-1", "zeek.conn", late);
    insert(0, "host", "AGENT", "agent-1", "process.network", proc);

    List<String> ids = null;
    for (boolean physical : List.of(false, true)) {
      if (physical) {
        execute(HuntReadModel.install(database, storage.readModel(true)));
        assertThat(storage.readModel(true).ready()).isTrue();
      }
      var result = reader.read(end.minusSeconds(60), end, end, List.of("2001:0db8:0:0:0:0:0:51"));
      assertThat(result.truncated()).isFalse();
      assertThat(result.lastAgentAt()).isEqualTo(end.minusSeconds(10));
      assertThat(result.lastRouterAt()).isEqualTo(end.minusSeconds(5));
      assertThat(result.sourceLastSeen()).containsEntry("SECURITY_ROUTER:sensor-2", end.minusSeconds(40))
          .containsEntry("AGENT:agent-1", end.minusSeconds(10));
      assertThat(result.rows()).hasSize(3);
      var currentIds = result.rows().stream().map(row -> row.get("id").toString()).sorted().toList();
      assertThat(currentIds).doesNotHaveDuplicates().allMatch(id -> id.matches("[a-f0-9]{64}"));
      if (physical) assertThat(currentIds).isEqualTo(ids);
      ids = currentIds;
      for (var row : result.rows()) {
        assertThat(row).containsOnlyKeys("at", "id", "event_type", "source_type", "source_id",
            "observed_asset_uid", "src_ip", "dst_ip", "src_port", "dst_port", "protocol",
            "connection_state", "connection_uid", "bytes_sent", "bytes_received", "process_name",
            "process_id", "local_orig", "local_resp");
        assertThat(row).containsEntry("src_ip", "2001:db8::10").containsEntry("dst_ip", destination)
            .containsEntry("src_port", 51001).containsEntry("dst_port", 443).containsEntry("protocol", "tcp");
        if (row.get("source_type").equals("AGENT")) {
          assertThat(row).containsEntry("process_name", "C:\\app.exe").containsEntry("process_id", "{abc}")
              .containsEntry("observed_asset_uid", "host");
          assertThat(Instant.parse(row.get("at").toString())).isEqualTo(end.minusSeconds(38));
        } else {
          assertThat(row).containsEntry("connection_state", "SF").containsEntry("connection_uid", "uid-1")
              .containsEntry("bytes_sent", 31).containsEntry("bytes_received", 145)
              .containsEntry("local_orig", true).containsEntry("local_resp", null);
          assertThat(Instant.parse(row.get("at").toString())).isEqualTo(end.minusSeconds(40));
        }
      }
      var clean = reader.read(end.minusSeconds(60), end, end, List.of("192.0.2.99"));
      assertThat(clean.rows()).isEmpty();
      assertThat(clean.lastAgentAt()).isEqualTo(end.minusSeconds(10));
      assertThat(clean.lastRouterAt()).isEqualTo(end.minusSeconds(5));
    }
  }

  @Test
  void reportsOverflowAfterDedupAndKeepsSourcesAbsentWhenThereAreNoEvents() throws Exception {
    Instant from = end.minusSeconds(60);
    var empty = reader.read(from, end, end, List.of("192.0.2.1"));
    assertThat(empty.lastRouterAt()).isNull();
    assertThat(empty.lastAgentAt()).isNull();
    execute("INSERT INTO " + database + ".manager_events SELECT fromUnixTimestamp64Milli(" +
        end.minusSeconds(10).toEpochMilli() + "), 'router', 'SECURITY_ROUTER', 'sensor','zeek.conn','INFO',"
        + "concat('{\"dst_ip\":\"192.0.2.1\",\"event_id\":\"',toString(number),'\"}') FROM numbers(4097)");
    insert(-35,"quiet-router","SECURITY_ROUTER","quiet","zeek.conn",Map.of("dst_ip","192.0.2.1","event_id","quiet-wire"));
    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      for (var result : List.of(reader.read(from, end, end, List.of("192.0.2.1")),
          reader.readIndicators(from,end,end,List.of(indicator("ip","192.0.2.1"))))) {
        assertThat(result.truncated()).isTrue();
        assertThat(result.coverageTruncated()).isFalse();
        assertThat(result.clippedSources()).containsExactly("SECURITY_ROUTER:sensor");
        assertThat(result.rows()).singleElement().satisfies(row -> assertThat(row).containsEntry("source_id","quiet"));
      }
    }
  }

  @Test void aCrowdedAuthSensorDoesNotSuppressACompleteOtherAccount() throws Exception {
    execute("INSERT INTO " + database + ".manager_events SELECT fromUnixTimestamp64Milli("
        + end.minusSeconds(3).toEpochMilli() + "), 'busy-host','AGENT','busy','auth.login.failure','INFO',"
        + "concat('{\"actor\":\"eve\",\"dedup_key\":\"distinct-',toString(number),'\"}') FROM numbers(1366)");
    for (int i = 0; i < 5; i++) insert(-30+i,"quiet-host","AGENT","quiet","auth.login.failure",
        Map.of("actor","alice","outcome","failure","dedup_key","quiet-" + i));
    insert(-20,"quiet-host","AGENT","quiet","auth.login.success",Map.of("actor","alice","outcome","success"));
    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      var result = reader.readActivity(end.minusSeconds(60),end,end);
      assertThat(result.truncated()).isTrue();
      assertThat(result.clippedSources()).containsExactly("AGENT:busy");
      assertThat(result.rows()).hasSize(6).allMatch(r -> r.get("source_id").equals("quiet"));
      assertThat(PriorityHuntAccountDetector.correlate(result.rows(),List.of(),List.of(),end))
          .extracting(PriorityHunt.Match::priority).containsExactly("P2");
    }
  }

  @Test void accountCoverageUsesFieldsAvailableForInvestigatingThisHost() throws Exception {
    insert(-50,"host","AGENT","edge","auth.login.failure",Map.of("actor","alice","outcome","failure"));
    insert(-42,"host","AGENT","edge","auth.login.success",Map.of("event_id",4624,"channel","Security",
        "TargetUserName","alice","TargetLogonId","0x123"));
    insert(-30,"host","AGENT","edge","auth.login.success",Map.of("event_id",4624,"session_id","0x41"));
    insert(-14,"host","AGENT","edge","auth.login.success",Map.of("event_id",4624,"channel","Security",
        "TargetUserName","alice","TargetLogonId","0x0"));
    var socket = Map.<String,Object>of("src_ip","10.0.0.8","dst_ip","8.8.8.8","src_port",51000,"dst_port",443,"proto","tcp");
    var linked = new HashMap<>(socket);
    linked.put("ProcessGuid","{8531ccaa-1baa-4da3-aa1e-ff15a0530bc1}");
    insert(-45,"host","AGENT","edge","process.network",linked);
    insert(-10,"host","AGENT","edge","process.network",socket);
    insert(-5,"host","AGENT","edge","process.network",Map.of("session_id","42"));
    insert(-2,"host","AGENT","edge","process.network",Map.of());
    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      var result = reader.readActivity(end.minusSeconds(60),end,end);
      assertThat(result.lastAgentAt()).isEqualTo(end.minusSeconds(2));
      assertThat(result.sourceSignals().get("AGENT:edge")).containsExactlyInAnyOrderEntriesOf(
          Map.of("AUTH",end.minusSeconds(14),"AUTH_SESSION",end.minusSeconds(42),"PROCESS_NETWORK",end.minusSeconds(45)));
    }
  }

  @Test void failureReadingOneTypedSourceStillAllowsAnIndependentSensorUsingTheSameId() throws Exception {
    insert(-20,"host","AGENT","shared","process.network",Map.of("dst_ip","8.8.8.8","event_id","socket"));
    insert(-10,"router","SECURITY_ROUTER","shared","zeek.conn",Map.of("dst_ip","8.8.8.8","event_id","wire"));
    var broken = new HuntStorage(new ManagerProperties("test","http://localhost",
        new ManagerProperties.ClickHouse(endpoint,database,"huntqa","huntqa-local-only","unused")),json) {
      @Override public List<Map<String,Object>> read(HuntSql.Statement sql,String queryId) {
        if (queryId.endsWith("-events") && sql.parameters().containsValue("AGENT:shared"))
          throw new IllegalStateException("simulated source read failure");
        return super.read(sql,queryId);
      }
    };
    var result = new PriorityHuntTelemetry(broken).read(end.minusSeconds(60),end,end,List.of("8.8.8.8"));
    assertThat(result.truncated()).isTrue();
    assertThat(result.clippedSources()).containsExactly("AGENT:shared");
    assertThat(result.rows()).singleElement().satisfies(r ->
        assertThat(r).containsEntry("source_type","SECURITY_ROUTER").containsEntry("source_id","shared"));
  }

  @Test
  void typedObservationsUseExactStructuredValuesForBothStorageFormats() throws Exception {
    String digest = "ab".repeat(32);
    String domain = "xn--bcher-kva.example";
    insert(-40, "router", "SECURITY_ROUTER", "router-1", "zeek.dns",
        Map.of("raw", Map.of("data", Map.of("query", "BÜCHER.example.", "id.orig_h", "10.0.0.4"))));
    insert(-30, "host", "AGENT", "sensor", "suricata.tls",
        Map.of("data", Map.of("tls", Map.of("sni", domain))));
    insert(-29, "host", "AGENT", "sensor", "suricata.http",
        Map.of("data", Map.of("http", Map.of("hostname", domain + ":8443", "url", "/private"))));
    insert(-27, "host", "AGENT", "agent", "process.dns", Map.of("fields", Map.of("QueryName", domain)));
    insert(-26, "host", "AGENT", "agent", "process.start",
        Map.of("fields", Map.of("Hashes", "MD5=abc,SHA256=" + digest.toUpperCase(), "Image", "app.exe")));
    insert(-25, "host", "AGENT", "sensor", "suricata.fileinfo",
        Map.of("data", Map.of("fileinfo", Map.of("sha256", digest))));
    insert(-25, "appliance", "SECURITY_ROUTER", "router-1", "zeek.files",
        Map.of("raw", Map.of("data", Map.of("sha256",digest,"uid","native-zeek-1"))));
    insert(-24, "host", "AGENT", "agent", "process.network",
        Map.of("fields", Map.of("DestinationIp", "192.0.2.7", "Initiated", "true")));
    // Strings copied into a display message, URL, unrelated event, or unrelated protocol field are not evidence.
    insert(-23, "host", "AGENT", "agent", "process.start", Map.of("message", digest, "Hashes", "SHA1=" + digest));
    insert(-22, "host", "AGENT", "sensor", "zeek.ssl", Map.of("query", domain, "server_name", "sub." + domain));
    insert(-21, "host", "AGENT", "sensor", "zeek.http", Map.of("url", "https://" + domain));
    insert(-21, "host", "AGENT", "sensor", "suricata.http",
        Map.of("host",domain,"data",Map.of("http",Map.of("hostname","actual.example"))));
    insert(-20, "host", "SYSLOG", "fake", "zeek.dns", Map.of("query", domain));
    var indicators = List.of(indicator("domain", domain), indicator("sha256", digest), indicator("ip", "192.0.2.7"));
    for (boolean physical : List.of(false, true)) {
      if (physical) { execute(HuntReadModel.install(database, storage.readModel(true))); storage.readModel(true); }
      var rows = reader.readIndicators(end.minusSeconds(60), end, end, indicators).rows();
      assertThat(rows).hasSize(8);
      var clean = reader.readIndicators(end.minusSeconds(60),end,end,List.of(indicator("domain","clean.example")));
      assertThat(clean.rows()).isEmpty();
      assertThat(clean.signalLastSeen()).isEqualTo(Map.of("DOMAIN",end.minusSeconds(21)));
      var byType = new HashMap<Object, Map<String, Object>>();
      rows.forEach(row -> byType.put(row.get("event_type"), row));
      assertThat(byType.get("zeek.dns")).containsEntry("dns_query", domain);
      assertThat(byType.get("suricata.tls")).containsEntry("tls_server_name", domain);
      assertThat(byType.get("suricata.http")).containsEntry("http_host", domain);
      assertThat(byType.get("process.dns")).containsEntry("dns_query", domain);
      assertThat(byType.get("process.start")).containsEntry("observed_sha256", digest);
      assertThat(byType.get("suricata.fileinfo")).containsEntry("observed_sha256", digest);
      assertThat(byType.get("zeek.files")).containsEntry("observed_sha256",digest).containsEntry("connection_uid","native-zeek-1");
      assertThat(byType.get("process.network")).containsEntry("initiated", true);
      assertThat(json.writeValueAsString(rows)).doesNotContain("/private", "command_line", "event_json", "message");
    }
  }

  @Test
  void indicatorBatchTypesSelectSignalsAndEvidenceWhileKeepingAllReportingSources() throws Exception {
    var ip = indicator("ip","192.0.2.7");
    var domain = indicator("domain","feed.example");
    var hash = indicator("sha256","ab".repeat(32));
    insert(-50,"router","SECURITY_ROUTER","edge","zeek.conn",Map.of("dest_ip",ip.value()));
    insert(-45,"host","AGENT","endpoint","process.network",
        Map.of("fields",Map.of("DestinationIp",ip.value(),"Initiated","true")));
    insert(-40,"router","SECURITY_ROUTER","dns","zeek.dns",Map.of("query",domain.value()));
    insert(-30,"router","SECURITY_ROUTER","files","zeek.files",Map.of("sha256",hash.value(),"uid","file-uid"));
    insert(-20,"host","AGENT","endpoint","inventory.snapshot",Map.of());
    insert(-10,"other","SYSLOG","untrusted","zeek.dns",Map.of("query",domain.value()));
    Instant from = end.minusSeconds(60);
    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      var ipOnly = reader.readIndicators(from,end,end,List.of(ip));
      assertThat(ipOnly.signalLastSeen()).isEqualTo(Map.of("ROUTER_FLOW",end.minusSeconds(50)));
      assertThat(ipOnly.rows()).extracting(row -> row.get("event_type")).containsExactly("process.network","zeek.conn");
      assertThat(ipOnly.rows().getFirst()).containsEntry("dst_ip",ip.value()).containsEntry("initiated",true);
      assertThat(ipOnly.rows()).allSatisfy(row -> assertThat(row)
          .doesNotContainKeys("dns_query","tls_server_name","http_host","observed_sha256"));

      var domainOnly = reader.readIndicators(from,end,end,List.of(domain));
      assertThat(domainOnly.signalLastSeen()).isEqualTo(Map.of("DOMAIN",end.minusSeconds(40)));
      assertThat(domainOnly.rows()).singleElement().satisfies(row -> assertThat(row)
          .containsEntry("dns_query",domain.value()).doesNotContainKey("observed_sha256"));
      var hashOnly = reader.readIndicators(from,end,end,List.of(hash));
      assertThat(hashOnly.signalLastSeen()).isEqualTo(Map.of("SHA256",end.minusSeconds(30)));
      assertThat(hashOnly.rows()).singleElement().satisfies(row -> assertThat(row)
          .containsEntry("observed_sha256",hash.value()).containsEntry("connection_uid","file-uid")
          .doesNotContainKeys("dns_query","tls_server_name","http_host"));

      var mixed = reader.readIndicators(from,end,end,List.of(ip,domain,hash));
      assertThat(mixed.signalLastSeen()).isEqualTo(Map.of("ROUTER_FLOW",end.minusSeconds(50),
          "DOMAIN",end.minusSeconds(40),"SHA256",end.minusSeconds(30)));
      assertThat(mixed.rows()).extracting(row -> row.get("id")).containsExactlyInAnyOrder(
          ipOnly.rows().get(0).get("id"),ipOnly.rows().get(1).get("id"),domainOnly.rows().getFirst().get("id"),
          hashOnly.rows().getFirst().get("id"));
      var empty = reader.readIndicators(from,end,end,List.of());
      assertThat(empty.rows()).isEmpty();
      assertThat(empty.signalLastSeen()).isEmpty();
      for (var result : List.of(ipOnly,domainOnly,hashOnly,mixed,empty)) {
        assertThat(result.sourceLastSeen()).isEqualTo(Map.of("AGENT:endpoint",end.minusSeconds(20),
            "SECURITY_ROUTER:edge",end.minusSeconds(50),"SECURITY_ROUTER:dns",end.minusSeconds(40),
            "SECURITY_ROUTER:files",end.minusSeconds(30)));
        assertThat(result.lastAgentAt()).isEqualTo(end.minusSeconds(20));
        assertThat(result.lastRouterAt()).isEqualTo(end.minusSeconds(30));
      }
    }
  }

  private PriorityHunt.Indicator indicator(String type, String value) {
    return new PriorityHunt.Indicator("test-" + type, value, "local", 90, end, null, null, type);
  }

  @Test
  void aLateRawAgentReceiptReopensTheCanonicalFailureBurstWithoutAStoredAt() throws Exception {
    long first = -3 * 86400;
    Instant received = end.minusSeconds(12), liveFrom = end.minusSeconds(2100);
    execute("CREATE TABLE " + database + ".qa_agent_receipts (received_at DateTime64(3,'UTC'),"
        + "source_id String,item_kind String,event_json String) ENGINE=MergeTree ORDER BY received_at");
    for (int i = 0; i < 5; i++) insert(first + i, "host", "AGENT", "a", "auth.login.failure",
        Map.of("actor","alice","outcome","failure","dedup_key","attempt-" + i));
    var asset = new org.castrelyx.manager.asset.Asset(1, "host", "Host", org.castrelyx.manager.asset.AssetType.LINUX_SERVER,
        "", "", "", "ACTIVE", end.plusSeconds(first-10), end);
    var bindings = List.of(new PriorityHunt.Binding("a","host",end.plusSeconds(first-10)));
    var prior = reader.readActivity(end.plusSeconds(first-1800),end.plusSeconds(first+1800),end);
    var weak = PriorityHuntAccountDetector.correlate(prior.rows(), List.of(asset), bindings, end).getFirst();
    assertThat(weak.priority()).isEqualTo("P3");
    assertThat(reader.lateActivity(end.minusSeconds(60),end,liveFrom)).isNull();
    var target = end.plusSeconds(first+30);
    for (var item : List.of(
        Map.of("observed_at",target.toString(),"event_type","auth.login.success","source_type","AGENT","source_id","a"),
        Map.of("observed_at",target.minusSeconds(3600).toString(),"event_type","inventory.state","source_type","AGENT","source_id","a"),
        Map.of("observed_at",target.minusSeconds(7200).toString(),"event_type","process.network","source_type","SYSLOG","source_id","a"),
        Map.of("observed_at",target.minusSeconds(7200).toString(),"event_type","process.network","source_type","AGENT","source_id","other"))) {
      var row = Map.of("received_at",received.toString().replace('T',' ').replace("Z",""), "source_id","a","item_kind","event",
          "event_json",json.writeValueAsString(Map.of("telemetry",Map.of("events",List.of(item)))));
      execute("INSERT INTO " + database + ".qa_agent_receipts FORMAT JSONEachRow\n" + json.writeValueAsString(row));
    }
    var requested = reader.lateActivity(end.minusSeconds(60),end,liveFrom);
    assertThat(requested).isEqualTo(new PriorityHuntTelemetry.LateWindow(target,target));
    var pending = reader.readActivity(target.minusSeconds(1800),target.plusSeconds(1800),end);
    assertThat(PriorityHuntAccountDetector.correlate(pending.rows(),List.of(asset),bindings,end).getFirst().priority()).isEqualTo("P3");
    insert(first+30,"host","AGENT","a","auth.login.success",Map.of("actor","alice","outcome","success","dedup_key","canonical-login"));
    execute("OPTIMIZE TABLE " + database + ".manager_events FINAL");
    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      assertThat(reader.lateActivity(end.minusSeconds(60),received.minusMillis(1),liveFrom)).isNull();
      var late = reader.lateActivity(end.minusSeconds(60),end,liveFrom);
      assertThat(late).as("receipt identifies the old event time after merging legacy canonical parts").isNotNull();
      assertThat(late.first()).isEqualTo(target);
      assertThat(late.last()).isEqualTo(target);
      assertThat(reader.lateActivity(end.plusMillis(1),end.plusSeconds(60),liveFrom)).isEqualTo(late);
      var data = reader.readActivity(late.first().minusSeconds(1800),late.last().plusSeconds(1800),end);
      var candidate = PriorityHuntAccountDetector.correlate(data.rows(),List.of(asset),bindings,end).getFirst();
      assertThat(candidate.priority()).isEqualTo("P2");
      assertThat(candidate.groupKey()).isEqualTo(weak.groupKey());
      assertThat(candidate.evidence()).hasSize(6);
      assertThat(candidate.evidence().getLast().at()).isEqualTo(target);
      assertThat(candidate.evidence().getLast().id()).isEqualTo(data.rows().stream()
          .filter(row -> row.get("event_type").equals("auth.login.success")).findFirst().orElseThrow().get("id"));
    }
  }

  @Test
  void findsOnlyRetainedUnstampedAccountActivityInOneCanonicalSliceWithoutRawReceipts() throws Exception {
    Instant from = end.minus(Duration.ofDays(29));
    int start = -29*86400;
    insert(start, "host", "AGENT", "a", "auth.login.failure", Map.of("dedup_key","legacy"));
    insert(start+15, "host", "AGENT", "a", "process.network", Map.of("stored_at", "unparseable"));
    insert(start+30, "host", "AGENT", "a", "process.start", Map.of("stored_at",end.minusSeconds(2).toString()));
    insert(start+35, "host", "SYSLOG", "a", "auth.login.success", Map.of());
    insert(start+45, "host", "AGENT", "a", "system.info", Map.of());
    insert(start+60, "host", "AGENT", "a", "auth.login.success", Map.of());
    execute("OPTIMIZE TABLE " + database + ".manager_events FINAL");
    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      var exact = reader.lateActivity(end.minusSeconds(60),end,end.minusSeconds(2100));
      assertThat(exact).isEqualTo(new PriorityHuntTelemetry.LateWindow(from.plusSeconds(30),from.plusSeconds(30)));
      assertThat(reader.unstampedActivity(from,from.plusSeconds(60),end))
          .isEqualTo(new PriorityHuntTelemetry.LateWindow(from,from.plusSeconds(15)));
      assertThat(reader.unstampedActivity(from.minusSeconds(60),from,end)).isNull();
    }
  }

  @Test
  void lateActivityUsesArrivalDeltaAndHistoricalEventTimeInBothSchemas() throws Exception {
    Instant receivedAfter = end.minusSeconds(60), liveFrom = end.minusSeconds(1800);
    assertThat(reader.lateActivity(receivedAfter,end,liveFrom)).isNull();
    insert(-7200,"host","AGENT","a","process.network",Map.of("stored_at",end.toString()));
    insert(-3600,"host","AGENT","a","account.privilege.add",Map.of("stored_at",end.minusSeconds(1).toString()));
    insert(-10800,"host","AGENT","a","auth.login.success",Map.of("stored_at",receivedAfter.toString()));
    insert(-10000,"host","AGENT","a","auth.login.failure",Map.of("stored_at",end.plusSeconds(1).toString()));
    insert(-8000,"host","AGENT","a","process.start",Map.of()); // Legacy fallback uses observed_at
    insert(-9000,"host","SYSLOG","s","auth.login.failure",Map.of("stored_at",end.toString()));
    insert(-1800,"host","AGENT","a","process.start",Map.of("stored_at",end.toString()));
    execute("OPTIMIZE TABLE " + database + ".manager_events FINAL");
    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      var late = reader.lateActivity(receivedAfter,end,liveFrom);
      assertThat(late.first()).isEqualTo(end.minusSeconds(7200));
      assertThat(late.last()).isEqualTo(end.minusSeconds(3600));
    }
  }

  @Test
  void readsAnAccountFailureBurstBeforeAnySuccessInBothStorageFormats() throws Exception {
    for (int i = 1; i <= 5; i++) {
      var payload = Map.of("event_id", 4625, "record_id", 7000+i, "dedup_key", "security-" + i,
          "provider", "Microsoft-Windows-Security-Auditing", "channel", "Security", "outcome", "failure",
          "TargetUserName", "alice", "TargetDomainName", "ACME");
      insert(-40, "host", "AGENT", "sensor", "auth.login.failure", payload);
      insert(-40, "host", "AGENT", "sensor", "auth.login.failure", payload);
    }
    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      var result = reader.readActivity(end.minusSeconds(60), end, end);
      assertThat(result.rows()).hasSize(5);
      assertThat(result.rows()).extracting(row -> row.get("native_event_id")).doesNotContainNull().doesNotHaveDuplicates();
      var host = new org.castrelyx.manager.asset.Asset(1, "host", "Workstation",
          org.castrelyx.manager.asset.AssetType.WINDOWS_HOST, "", "", "", "ACTIVE", end.minusSeconds(60), end);
      var matches = PriorityHuntAccountDetector.correlate(result.rows(), List.of(host),
          List.of(new PriorityHunt.Binding("sensor", "host", end.minusSeconds(60))), end);
      assertThat(matches).hasSize(1);
      assertThat(matches.getFirst().priority()).isEqualTo("P3");
      assertThat(matches.getFirst().evidence()).hasSize(5);
    }
  }

  @Test
  void accountActivityScopesProcessEvidenceToActiveAuthSourcesAndUsesRoleSpecificWindowsIds() throws Exception {
    for (int i = 0; i < 5; i++) insert(-50-i, "host", "AGENT", "agent", "auth.login.failure", Map.of("event_id", 4625, "actor", "wrong",
        "fields", Map.of("SubjectLogonId", "0x3e7", "TargetUserName", "alice", "TargetDomainName", "CORP")));
    insert(-40, "host", "AGENT", "agent", "auth.login.success",
        Map.of("event_id", 4624, "fields", Map.of("TargetUserName","alice", "TargetLogonId","0x1234")));
    insert(-30, "host", "AGENT", "agent", "auth.privilege.assigned",
        Map.of("event_id", 4672, "fields", Map.of("SubjectUserName","alice", "SubjectDomainName", "CORP", "SubjectLogonId","0x1234")));
    insert(-28, "host", "AGENT", "agent", "account.privilege.add",
        Map.of("event_id",4732,"fields",Map.of("SubjectUserName","admin","MemberSid","S-1-5-21-100",
            "TargetSid","S-1-5-32-544","ProviderName","Microsoft-Windows-Security-Auditing","Channel","Security")));
    insert(-27,"host","AGENT","agent","auth.privilege.sudo",Map.of("actor","root","program","sudo",
        "message","alice : TTY=unknown ; PWD=/tmp ; USER=root ; COMMAND=/usr/bin/private-argument USER=someone"));
    insert(-25, "host", "AGENT", "agent", "process.start",
        Map.of("event_id", 1, "fields", Map.of("User","CORP\\alice", "LogonGuid","wrong-namespace",
            "LogonId","0x1234", "ProcessGuid","proc-1")));
    insert(-20, "host", "AGENT", "agent", "process.network",
        Map.of("event_id", 3, "fields", Map.of("User","CORP\\alice", "Initiated","true", "ProcessGuid","proc-1")));
    execute("INSERT INTO " + database + ".manager_events SELECT fromUnixTimestamp64Milli(" +
        end.minusSeconds(5).toEpochMilli() + "), 'host','AGENT','other','process.network','INFO',"
        + "concat('{\"dedup_key\":\"',toString(number),'\"}') FROM numbers(4097)");
    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database, storage.readModel(true))); storage.readModel(true); }
      var result = reader.readActivity(end.minusSeconds(60), end, end);
      assertThat(result.truncated()).isFalse();
      assertThat(result.rows()).hasSize(11);
      var byType = new HashMap<Object, Map<String,Object>>();
      result.rows().forEach(row -> byType.put(row.get("event_type"),row));
      assertThat(byType.get("auth.login.failure")).containsEntry("actor","alice").containsEntry("realm","CORP")
          .containsEntry("session_id","");
      assertThat(byType.get("auth.login.success")).containsEntry("session_id","0x1234");
      assertThat(byType.get("auth.privilege.assigned")).containsEntry("actor","alice").containsEntry("realm","CORP")
          .containsEntry("session_id","0x1234");
      assertThat(byType.get("process.start")).containsEntry("process_guid","proc-1").containsEntry("session_id","0x1234");
      assertThat(byType.get("process.network")).containsEntry("actor","CORP\\alice").containsEntry("initiated",true);
      assertThat(byType.get("account.privilege.add")).containsEntry("member_sid","S-1-5-21-100")
          .containsEntry("group_sid","S-1-5-32-544").containsEntry("actor","admin").containsEntry("channel","Security");
      assertThat(byType.get("auth.privilege.sudo")).containsEntry("sudo_caller","alice").containsEntry("sudo_run_as","root");
      assertThat(json.writeValueAsString(result.rows())).doesNotContain("private-argument", "message");
      assertThat(result.sourceLastSeen()).containsKey("AGENT:other");
      assertThat(result.signalLastSeen()).containsEntry("AUTH",end.minusSeconds(40)).doesNotContainKey("PROCESS_NETWORK");
    }
  }

  @Test
  void tooManyReportingSensorsAffectsCoverageButLeavesCompleteEvidenceUsable() throws Exception {
    execute("INSERT INTO " + database + ".manager_events SELECT fromUnixTimestamp64Milli(" +
        end.minusSeconds(10).toEpochMilli() + "), 'host', 'AGENT', toString(number),'process.start','INFO',"
        + "'{}' FROM numbers(1025)");
    insert(-8,"router","SECURITY_ROUTER","quiet-edge","zeek.conn",Map.of("dst_ip","192.0.2.1","event_id","kept"));
    for (int i=0; i<5; i++) insert(-40-i,"hidden-host","AGENT","hidden","auth.login.failure",
        Map.of("actor","alice","dedup_key","hidden-login-"+i,"outcome","failure"));
    insert(-35,"hidden-host","AGENT","hidden","process.network",Map.of("dst_ip","192.0.2.1","dedup_key","hidden-socket"));
    var result = reader.read(end.minusSeconds(60), end, end, List.of("192.0.2.1"));
    assertThat(result.coverageTruncated()).isTrue();
    assertThat(result.clippedSources()).contains("*");
    assertThat(result.sourceLastSeen().keySet().stream().filter(key -> key.startsWith("AGENT:"))).hasSize(1024);
    assertThat(result.rows()).singleElement().satisfies(row -> assertThat(row).containsEntry("source_id","quiet-edge"));
    assertThat(result.lastAgentAt()).isEqualTo(end.minusSeconds(10));
    var account = reader.readActivity(end.minusSeconds(60),end,end,"AGENT:hidden");
    assertThat(account.coverageTruncated()).isFalse();
    assertThat(account.sourceLastSeen()).containsOnlyKeys("AGENT:hidden");
    assertThat(account.rows()).hasSize(6).allMatch(r -> "hidden".equals(r.get("source_id")));
    var intel = reader.readIndicators(end.minusSeconds(60),end,end,List.of(indicator("ip","192.0.2.1")),"AGENT:hidden");
    assertThat(intel.sourceLastSeen()).containsKey("AGENT:hidden");
    assertThat(intel.clippedSources()).doesNotContain("AGENT:hidden");
    assertThat(intel.rows()).extracting(r -> r.get("source_id")).containsExactlyInAnyOrder("hidden","quiet-edge");
  }

  @Test
  void nativeNoticesUseAnUnambiguousAuthenticatedWireParentAndCollapseFiveDerivedRules() throws Exception {
    String dst = "8.8.8.8";
    var wireData = Map.of("uid","Cn1","id.orig_h","10.0.0.1","id.resp_h",dst,"proto","tcp");
    insert(-35,"router","SECURITY_ROUTER","edge","zeek.conn",Map.of("event_id","wire","raw",Map.of("data",wireData)));
    var noticeData = Map.of("conn",Map.of("uid","Cn1"),"msg","private notice payload");
    for (int i = 0; i < 5; i++) insert(-30+i,"router","SECURITY_ROUTER","edge","zeek.notice",
        Map.of("event_id","n"+i,"raw",Map.of("data",noticeData)));
    insert(-34,"router","AGENT","edge","zeek.notice",Map.of("event_id","forged","raw",Map.of("data",noticeData)));
    insert(-34,"router","SECURITY_ROUTER","edge","zeek.notice",Map.of("event_id","late","stored_at",end.plusSeconds(5).toString(),"raw",Map.of("data",noticeData)));
    insert(-34,"router","SECURITY_ROUTER","other","zeek.notice",Map.of("event_id","other-source","raw",Map.of("data",noticeData)));
    insert(-20,"router","SECURITY_ROUTER","edge","zeek.conn",
        Map.of("event_id","wire2","raw",Map.of("data",Map.of("uid","Cn2","id.resp_h",dst))));
    insert(-19,"router","SECURITY_ROUTER","edge","zeek.conn",
        Map.of("event_id","reused","raw",Map.of("data",Map.of("uid","Cn2","id.resp_h","8.8.4.4"))));
    insert(-18,"router","SECURITY_ROUTER","edge","zeek.notice",
        Map.of("event_id","ambiguous","raw",Map.of("data",Map.of("uid","Cn2"))));
    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      var wires = reader.read(end.minusSeconds(60),end,end,List.of(dst)).rows();
      var evidence = new ArrayList<PriorityHunt.Evidence>();
      for (var wire : wires) evidence.add(new PriorityHunt.Evidence(String.valueOf(wire.get("id")), "edge", "zeek.conn",
          Instant.parse(String.valueOf(wire.get("at"))), "wire"));
      var match = new PriorityHunt.Match("group","candidate","a","a","10.0.0.1",dst,"edge","P1","HIGH",
          end.minusSeconds(35),end.minusSeconds(20),2,List.of(),List.of(),evidence);
      var enriched = new PriorityHuntRouterNotices(storage).enrich(List.of(match),wires,end).getFirst();
      assertThat(enriched.evidence()).hasSize(3);
      var receipt = enriched.evidence().getLast();
      assertThat(receipt.relation()).isEqualTo("DERIVED");
      assertThat(receipt.at()).isEqualTo(end.minusSeconds(30));
      assertThat(receipt.originId()).isEqualTo(evidence.stream().filter(e -> e.at().equals(end.minusSeconds(35))).findFirst().orElseThrow().originId());
      assertThat(receipt.summary()).doesNotContain("private");
    }
  }

  private void insert(long seconds, String asset, String sourceType, String source, String type, Map<String, ?> payload)
      throws Exception {
    var row = Map.of("observed_at", end.plusSeconds(seconds).toString().replace('T', ' ').replace("Z", ""),
        "asset_uid", asset, "source_type", sourceType, "source_id", source, "event_type", type,
        "event_json", json.writeValueAsString(payload));
    execute("INSERT INTO " + database + ".manager_events FORMAT JSONEachRow\n" + json.writeValueAsString(row));
  }

  private void execute(String sql) throws Exception {
    var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(30))
        .header("X-ClickHouse-User", "huntqa").header("X-ClickHouse-Key", "huntqa-local-only")
        .POST(HttpRequest.BodyPublishers.ofString(sql)).build(), HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
  }
}
