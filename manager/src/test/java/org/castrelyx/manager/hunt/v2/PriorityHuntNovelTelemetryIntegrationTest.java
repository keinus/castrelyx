package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.castrelyx.manager.config.ManagerProperties;
import org.castrelyx.manager.telemetry.CanonicalTelemetrySchema;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "HUNT_TEST_CLICKHOUSE_URL", matches = ".+")
class PriorityHuntNovelTelemetryIntegrationTest {
  private static final String SENSOR = "edge";
  private static final String SRC = "fd01::7", DST = "2606:4700:4700::1111";
  private static final String OTHER = "1.1.1.1";
  private final Instant from = Instant.now().truncatedTo(ChronoUnit.DAYS).minusSeconds(3600);
  private final Instant until = from.plusSeconds(1800);
  private final String endpoint = System.getenv("HUNT_TEST_CLICKHOUSE_URL");
  private final String database = "hunt_novel_test_" + UUID.randomUUID().toString().replace("-", "");
  private final ObjectMapper json = new ObjectMapper();
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<Map<String,Object>> pending = new ArrayList<>();
  private final HuntStorage storage = new HuntStorage(new ManagerProperties("test", "http://localhost",
      new ManagerProperties.ClickHouse(endpoint, database, "huntqa", "huntqa-local-only", "unused")), json);
  private final PriorityHuntNovelTelemetry reader = new PriorityHuntNovelTelemetry(storage);

  @BeforeEach void setup() throws Exception {
    execute("CREATE DATABASE " + database);
    execute(CanonicalTelemetrySchema.createEvents(database));
  }

  @AfterEach void cleanup() throws Exception {
    execute("DROP DATABASE IF EXISTS " + database);
  }

  @Test void aWarningOnAMiddleMemberIdentifiesOnlyItsActualParentInBothSchemas() throws Exception {
    history(SENSOR, "fd01:0:0:0:0:0:0:7", OTHER, 1, 2, 7);
    // IPv6 aliases, an out-of-window visit, rejected attempts and other sources cannot veto novelty.
    wire(from.minus(7, ChronoUnit.DAYS).minusMillis(1), SENSOR, SRC, DST, "expired", 8443, "SF");
    wire(from.minusSeconds(15), SENSOR, SRC, DST, "rejected", 443, "REJ");
    wire(from.minusSeconds(13), "other-router", SRC, DST, "other-router-visit", 443, "SF");
    wire(from.minusSeconds(12), SENSOR, "fd01::8", DST, "other-source-visit", 443, "SF");
    var lateVisit = wire(from.minusSeconds(10), SENSOR, SRC, DST, "late-visit", 22, "SF");
    lateVisit.put("stored_at", until.plusMillis(1).toString());
    for (int i = 0; i < 20; i++) {
      var envelope = wire(from.plusSeconds(i * 30L), SENSOR, i % 2 == 0 ? SRC : "fd01:0:0:0:0:0:0:7",
          i % 2 == 0 ? DST : "2606:4700:4700:0:0:0:0:1111", "wire-" + i, 443, "SF");
      if (i==10) envelope.put("flow_id","generic-flow-id");
    }
    wire(from.plusSeconds(300), SENSOR, SRC, DST, "mirror-with-another-uid", 443, "SF");
    wire(from.plusSeconds(300), SENSOR, SRC, DST, "wire-10", 443, "SF").put("flow_id","generic-flow-id");
    warning(from.plusSeconds(301), SENSOR, "zeek.notice","sensor-health",
        Map.of("uid","wire-10","note","PacketFilter::Dropped_Packets"));
    warning(from.plusSeconds(302), SENSOR, "zeek.weird", "real-warning",
        Map.of("uid","wire-10","name","bad_TCP_checksum","msg","private display message"));
    warning(from.plusSeconds(302), SENSOR, "zeek.weird", "real-warning", Map.of("uid","wire-10","name","bad_TCP_checksum"));
    warning(from.plusSeconds(303), SENSOR, "zeek.notice", "derived-again", Map.of("conn",Map.of("uid","wire-10")));
    wire(until.minusMillis(4), SENSOR, SRC, OTHER, "last-coverage", 22, "SF");
    wire(until.minusMillis(2), SENSOR, SRC, DST, "late-flow", 443, "SF")
        .put("stored_at", until.plusMillis(1).toString());
    wire(until, SENSOR, SRC, DST, "end-exclusive", 443, "SF");
    flush();

    List<Map<String,Object>> first = null;
    for (boolean physical : List.of(false, true)) {
      if (physical) {
        execute(HuntReadModel.install(database,storage.readModel(true)));
        assertThat(storage.readModel(true).ready()).isTrue();
      }
      var result = reader.read(from, until, until);
      assertThat(result.limited()).isFalse();
      assertThat(result.historyMissing()).isFalse();
      assertThat(result.sensorNotices()).isOne();
      assertThat(result.lastRouterAt()).isEqualTo(until.minusMillis(4));
      assertThat(result.flows()).hasSize(20);
      assertThat(result.flows()).extracting(r -> r.get("connection_uid"))
          .contains("wire-0","wire-10","wire-19").doesNotContain("mirror-with-another-uid","late-flow","end-exclusive");
      var receipts = result.flows().stream().filter(r -> r.containsKey("notice_id")).toList();
      assertThat(receipts).singleElement().satisfies(r -> {
        assertThat(r).containsEntry("connection_uid","wire-10").containsEntry("notice_kind","zeek.weird")
            .containsEntry("notice_name","bad_TCP_checksum");
        assertThat(r.get("notice_id").toString()).matches("[0-9a-f]{64}");
        assertThat(Instant.parse(r.get("notice_at").toString())).isEqualTo(from.plusSeconds(302));
      });
      assertThat(result.flows().getFirst()).containsKeys("at","id","event_type","source_type","source_id",
          "observed_asset_uid","src_ip","dst_ip","src_port","dst_port","protocol","connection_state",
          "connection_uid","bytes_sent","bytes_received","process_name","process_id","local_orig","local_resp");
      if (first != null) assertThat(result.flows()).containsExactlyInAnyOrderElementsOf(first);
      first = result.flows();
    }
  }

  @Test void differentPortsCountAsPriorVisitsAndDailyCoverageIsScopedToTheSameSourceAndRouter() throws Exception {
    history(SENSOR, SRC, OTHER, 1, 2, 3);
    wire(from.minusSeconds(1), SENSOR, "fd01:0:0:0:0:0:0:7", "2606:4700:4700:0:0:0:0:1111", "past", 22, "S1");
    wire(from, SENSOR, SRC, DST, "known", 443, "SF");
    sequence(SRC,DST);
    warning(from.plusSeconds(1), SENSOR, "zeek.notice", "known-notice", Map.of("conn",Map.of("uid","known")));
    history(SENSOR, "10.11.0.7", OTHER, 1, 2);
    wire(from.minus(1,ChronoUnit.DAYS).minusSeconds(1), SENSOR, "10.11.0.7", OTHER, "same-day", 80, "SF");
    wire(from.minus(3,ChronoUnit.DAYS), SENSOR, "10.11.0.7", OTHER, "not-established", 80, "S0");
    wire(from.minus(4,ChronoUnit.DAYS), "other-router", "10.11.0.7", OTHER, "wrong-router", 80, "SF");
    wire(from.minus(5,ChronoUnit.DAYS), SENSOR, "10.11.0.8", OTHER, "wrong-source", 80, "SF");
    wire(from.plusSeconds(15), SENSOR, "10.11.0.7", DST, "poor", 443, "SF");
    sequence("10.11.0.7",DST);
    warning(from.plusSeconds(16), SENSOR, "zeek.weird", "poor-notice", Map.of("uid","poor"));
    flush();
    var result = reader.read(from,until,until);
    assertThat(result.flows()).isEmpty();
    assertThat(result.limited()).isFalse();
    assertThat(result.historyMissing()).isTrue();
  }

  @Test void discoversPublicPeriodicDestinationsWithoutIocOrSecurityWarningsAndExcludesLocalTrafficInBothSchemas() throws Exception {
    history(SENSOR, SRC, OTHER, 1, 2, 3);
    sequence(SRC, OTHER);
    sequence(SRC, DST);
    for (String local : List.of("224.0.0.251","::ffff:224.0.0.251","ff02::fb","169.254.7.7","febf::9","255.255.255.255"))
      for (int i = 0; i < 20; i++)
        add(from.plusSeconds(60 + i * 30L), "SECURITY_ROUTER", SENSOR, "zeek.conn", local + i,
            Map.of("uid",local + i,"id.orig_h",SRC,"id.resp_h",local,"id.orig_p",5353,"id.resp_p",5353,
                "conn_state","SF","proto","udp","local_orig",true));
    warning(from.plusSeconds(61), SENSOR, "zeek.notice", "sensor-only",
        Map.of("conn",Map.of("uid","seq-"+SRC+"-"+DST+"-0"),"note","CaptureLoss::Too_Little_Traffic"));
    flush();

    for (boolean physical : List.of(false, true)) {
      if (physical) {
        execute(HuntReadModel.install(database,storage.readModel(true)));
        assertThat(storage.readModel(true).ready()).isTrue();
      }
      var data = reader.read(from, until, until);
      assertThat(data.limited()).isFalse();
      assertThat(data.historyMissing()).isFalse();
      assertThat(data.scanned()).isEqualTo(160);
      assertThat(data.sensorNotices()).isOne();
      assertThat(data.excludedLocal()).isEqualTo(120);
      assertThat(data.sources()).containsExactlyEntriesOf(Map.of(SENSOR,from.plusSeconds(630)));
      assertThat(data.flows()).hasSize(20).allSatisfy(flow ->
          assertThat(flow).containsEntry("dst_ip",DST).doesNotContainKey("notice_id"));
      assertThat(PriorityHuntNovelDetector.correlate(data.flows(), List.of(), until))
          .extracting(PriorityHunt.Match::priority).containsExactly("P3");
      var indicator = new PriorityHunt.Indicator("qa-ip",DST,"fixture",80,from,null,null);
      var known = PriorityHuntCorrelator.correlate(data.flows(),List.of(indicator),List.of(),List.of(),until);
      assertThat(new PriorityHuntRouterNotices(storage).enrich(known,data.flows(),until)).singleElement().satisfies(m -> {
        assertThat(m.priority()).isEqualTo("P2");
        assertThat(m.evidence()).extracting(PriorityHunt.Evidence::kind).contains("indicator.ip","zeek.conn").doesNotContain("zeek.notice");
      });
      var scenarios = new HuntScenarios();
      var query = new HuntQuery(from,until,null,"","event_type","count",100,null);
      var statement = scenarios.compile(scenarios.require("D01"),query,until,Map.of(),new HuntSql(database,Map.of(),physical));
      assertThat(storage.readSmallBlocks(statement,"hunt-" + UUID.randomUUID() + "-test"))
          .extracting(r -> r.get("dst_ip")).containsExactlyInAnyOrder(OTHER,DST);
    }
  }

  @Test void missingHistoryIdentifiesOnlyFreshRoutersWithoutThreeBaselineDays() throws Exception {
    history("ready-edge",SRC,OTHER,1,2,3);
    history("new-edge",SRC,OTHER,1,2);
    for (var sensor : List.of("ready-edge","new-edge"))
      for (int i=0;i<20;i++) wire(from.plusSeconds(i*30L),sensor,SRC,DST,"wire-"+i,443,"SF");
    flush();
    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      var both = reader.read(from,until,until);
      assertThat(both.sources()).containsOnlyKeys("ready-edge","new-edge");
      assertThat(both.historyMissing()).isTrue();
      assertThat(both.missingHistorySources()).containsExactly("new-edge");
      assertThat(both.flows()).hasSize(20).allMatch(row -> row.get("source_id").equals("ready-edge"));
      var ready = reader.read(from,until,until,"SECURITY_ROUTER:ready-edge");
      assertThat(ready.historyMissing()).isFalse();
      assertThat(ready.missingHistorySources()).isEmpty();
      var missing = reader.read(from,until,until,"SECURITY_ROUTER:new-edge");
      assertThat(missing.historyMissing()).isTrue();
      assertThat(missing.missingHistorySources()).containsExactly("new-edge");
    }
  }

  @Test void captureLossWithNoWireStillSurfacesAsSensorCoverage() throws Exception {
    var seen = until.minusSeconds(15);
    for (int i = 0; i < 2; i++)
      warning(seen,SENSOR,"zeek.notice","sensor-health",Map.of("note","CaptureLoss::Too_Little_Traffic"));
    flush();
    var result = reader.read(from,until,until);
    assertThat(result.scanned()).isZero();
    assertThat(result.lastRouterAt()).isNull();
    assertThat(result.sources()).isEmpty();
    assertThat(result.sensorNotices()).isOne();
    assertThat(result.flows()).isEmpty();
  }

  @Test void aFocusedRecheckReadsOnlyThatRoutersHistoryFlowsAndWarnings() throws Exception {
    for (String sensor : List.of("main-edge","other-edge")) {
      history(sensor,SRC,OTHER,1,2,3);
      for (int i=0; i<20; i++) wire(from.plusSeconds(i*30L),sensor,SRC,DST,"wire-"+i,443,"SF");
    }
    warning(from.plusSeconds(35),"other-edge","zeek.notice","other-warning",Map.of("uid","wire-1","note","Scan::Address_Scan"));
    flush();
    var selected = reader.read(from,until,until,"SECURITY_ROUTER:main-edge");
    assertThat(selected.sources()).containsOnlyKeys("main-edge");
    assertThat(selected.scanned()).isEqualTo(20);
    assertThat(selected.flows()).hasSize(20).allMatch(r -> !r.containsKey("notice_id"));
    assertThat(PriorityHuntNovelDetector.correlate(selected.flows(),List.of(),until)).extracting(PriorityHunt.Match::priority)
        .containsExactly("P3");
    var other = reader.read(from,until,until,"other-edge");
    assertThat(PriorityHuntNovelDetector.correlate(other.flows(),List.of(),until)).extracting(PriorityHunt.Match::priority)
        .containsExactly("P2");
  }

  @Test void aLateRetainedVisitCanExplainOnlyTheTrackedOriginalSourceAndBaseline() throws Exception {
    history(SENSOR,SRC,OTHER,1,2,3);
    sequence(SRC,DST);
    var late = wire(from.minus(2,ChronoUnit.DAYS),SENSOR,SRC,DST,"prior-visit",80,"SF");
    late.put("stored_at",until.plusSeconds(1).toString());
    sequence(SRC,"8.8.8.8");
    wire(from.minusSeconds(5),"another",SRC,"8.8.8.8","other-sensor",443,"SF");
    wire(from.minusSeconds(5),SENSOR,"fd01::9","8.8.8.8","other-host",443,"SF");
    wire(from.minus(8,ChronoUnit.DAYS),SENSOR,SRC,"8.8.8.8","old",443,"SF");
    wire(from.minusSeconds(3),SENSOR,SRC,"8.8.8.8","attempt",443,"S0");
    flush();
    var original = PriorityHuntNovelDetector.correlate(reader.read(from,until,until).flows(),List.of(),until);
    assertThat(original).hasSize(2).allMatch(m -> m.priority().equals("P3"));
    assertThat(reader.explainPriorVisits(original,until)).isEmpty();
    warning(from.plusSeconds(61),SENSOR,"zeek.notice","real-security-warning",
        Map.of("uid","seq-"+SRC+"-"+DST+"-0","note","Scan::Address_Scan"));
    flush();
    var warned = PriorityHuntNovelDetector.correlate(reader.read(from,until,until).flows(),List.of(),until).stream()
        .filter(m -> "P2".equals(m.priority())).toList();
    assertThat(warned).hasSize(1);
    for (boolean physical : List.of(false, true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      var checked = reader.explainPriorVisits(original,until.plusSeconds(1));
      assertThat(checked).singleElement().satisfies(m -> {
        var initial = original.stream().filter(c -> c.destinationIp().equals(m.destinationIp())).findFirst().orElseThrow();
        assertThat(m.groupKey()).isEqualTo(initial.groupKey());
        assertThat(m.firstSeenAt()).isEqualTo(initial.firstSeenAt());
        assertThat(m.evidence()).filteredOn(e -> e.relation().equals("COUNTEREVIDENCE")).singleElement().satisfies(e -> {
          assertThat(e.kind()).isEqualTo("activity.explained");
          assertThat(e.id()).matches("[0-9a-f]{64}");
          assertThat(e.at()).isEqualTo(from.minus(2,ChronoUnit.DAYS));
          assertThat(e.originId()).isEqualTo(SENSOR + ":" + e.id() + ":" + e.at());
        });
      });
      assertThat(reader.explainPriorVisits(checked,until.plusSeconds(2))).isEmpty();
      assertThat(reader.explainPriorVisits(warned,until.plusSeconds(1))).singleElement().satisfies(m -> {
        assertThat(m.priority()).isEqualTo("P3");
        assertThat(m.groupKey()).isEqualTo(warned.getFirst().groupKey());
        assertThat(m.evidence()).extracting(PriorityHunt.Evidence::kind).contains("zeek.notice","activity.explained");
      });
    }
  }

  @Test void receiptTimeSelectsOldConnectionAndSecurityNoticeButSkipsHealthAndExpiredHistory() throws Exception {
    var after = until.minusSeconds(10);
    var old = from.minus(5,ChronoUnit.DAYS);
    wire(old,SENSOR,SRC,DST,"old-wire",443,"SF").put("stored_at",after.plusMillis(1).toString());
    warning(old.plusSeconds(30),SENSOR,"zeek.notice","security",Map.of("uid","old-wire","note","Scan::Address_Scan"))
        .put("stored_at",until.toString());
    warning(old.minusSeconds(10),SENSOR,"zeek.notice","health",Map.of("uid","old-wire","note","CaptureLoss::Too_Little_Traffic"))
        .put("stored_at",until.toString());
    wire(old.minusSeconds(100),SENSOR,SRC,DST,"already-received",443,"SF").put("stored_at",after.toString());
    wire(from.minus(24,ChronoUnit.DAYS),SENSOR,SRC,DST,"outside-baseline-retention",443,"SF").put("stored_at",until.toString());
    wire(old.plusSeconds(40),SENSOR,SRC,DST,"future-stored",443,"SF").put("stored_at",until.plusMillis(1).toString());
    flush();
    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      assertThat(reader.late(after,until,from)).isEqualTo(new PriorityHuntTelemetry.LateWindow(old,old.plusSeconds(30)));
    }
  }

  @Test void nativeEvidenceRequiresAnAuthenticatedUniqueParentWithinThirtyMinutesAndAsOf() throws Exception {
    history(SENSOR, SRC, OTHER, 1, 2, 3);
    sequence(SRC,DST);
    for (var uid : List.of("forged", "family", "context", "late", "wrong-sensor", "reused", "no-native"))
      wire(from.plusSeconds(20), SENSOR, SRC, DST, uid, 443, "SF");
    wire(from.plusSeconds(28), SENSOR, SRC, DST, "unwarned", 443, "SF");
    add(from.plusSeconds(23),"AGENT",SENSOR,"zeek.notice","forged-warning",Map.of("uid","forged"));
    warning(from.plusSeconds(24),SENSOR,"zeek.weird","wrong-family",Map.of("uid","family")).put("log_family","audit");
    warning(from.plusSeconds(25),SENSOR,"incident.open","audit-mirror",Map.of("uid","context")).put("target","context");
    warning(from.plusSeconds(26),SENSOR,"zeek.notice","late-warning",Map.of("uid","late"))
        .put("stored_at",until.plusMillis(1).toString());
    warning(from.plusSeconds(27),"another","zeek.weird","wrong-sensor-warning",Map.of("uid","wrong-sensor"));
    wire(from.minusSeconds(2),SENSOR,SRC,OTHER,"reused",80,"REJ");
    warning(from.plusSeconds(30),SENSOR,"zeek.notice","ambiguous",Map.of("uid","reused"));
    warning(from.plusSeconds(31),SENSOR,"zeek.weird","ip-only",Map.of("id.orig_h",SRC,"id.resp_h",DST,
        "flow_id","no-native","community_id","no-native")).put("uid","no-native");
    wire(from,SENSOR,SRC,DST,"too-early",443,"SF");
    warning(from.plusSeconds(1810),SENSOR,"zeek.notice","too-far",Map.of("uid","too-early"));
    warning(until,SENSOR,"zeek.notice","at-end",Map.of("uid","unwarned","note","unsafe name / or message"));
    flush();
    var result = reader.read(from,until,until);
    assertThat(result.flows()).noneMatch(f -> f.containsKey("notice_id"));
    assertThat(result.limited()).isFalse();
    assertThat(result.historyMissing()).isFalse();
    var wider = reader.read(from,until.plusSeconds(20),until.plusSeconds(20));
    assertThat(wider.flows().stream().filter(f -> f.containsKey("notice_id")).map(f -> f.get("connection_uid")))
        .contains("unwarned").doesNotContain("too-early","forged","family","context","wrong-sensor","reused","no-native");
    assertThat(wider.flows().stream().filter(f -> "unwarned".equals(f.get("connection_uid"))))
        .singleElement().satisfies(r -> assertThat(r).doesNotContainKey("notice_name"));
  }

  @Test void unrelatedWarningFloodLeavesEmptyWindowsAndCompletePeriodicServicesAssessableInBothSchemas() throws Exception {
    history(SENSOR,SRC,OTHER,1,2,3);
    for (int i=1; i<=40; i++) {
      String uid = "isolated-" + i;
      wire(from.plusSeconds(i),SENSOR,"10.8.0."+i,DST,uid,443,"SF");
      warning(from.plusSeconds(i+1L),SENSOR,"zeek.notice","notice-"+uid,Map.of("uid",uid));
    }
    String unwarned = "8.8.4.4";
    for (int i=0; i<70; i++) {
      String uid = "other-service-" + i;
      wire(from.plusSeconds(1),SENSOR,SRC,unwarned,uid,8000+i,"SF");
      warning(from.plusSeconds(2),SENSOR,"zeek.weird","notice-"+uid,Map.of("uid",uid));
      String incoming = "incoming-" + i;
      add(from.plusMillis(100+i), "SECURITY_ROUTER",SENSOR,"zeek.conn","event-"+incoming,
          Map.of("uid",incoming,"id.orig_h",SRC,"id.resp_h",unwarned,"id.orig_p",51000,"id.resp_p",443,
              "conn_state","SF","proto","tcp","local_orig",false,"local_resp",true));
      warning(from.plusSeconds(1),SENSOR,"zeek.notice","notice-"+incoming,Map.of("uid",incoming));
    }
    sequence(SRC,unwarned);
    sequence(SRC,DST);
    String parent = "seq-"+SRC+"-"+DST+"-10";
    warning(from.plusSeconds(361),SENSOR,"zeek.notice","corroborating",Map.of("uid",parent));
    flush();

    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      var empty = reader.read(from,from.plusSeconds(60),until,SENSOR);
      assertThat(empty.scanned()).isEqualTo(180);
      assertThat(empty.limited()).isFalse();
      assertThat(empty.historyMissing()).isFalse();
      assertThat(empty.flows()).isEmpty();

      var complete = reader.read(from,until,until);
      assertThat(complete.limited()).isFalse();
      assertThat(complete.flows()).hasSize(40);
      assertThat(complete.flows().stream().filter(r -> r.containsKey("notice_id")))
          .extracting(r -> r.get("connection_uid")).containsExactly(parent);
      var matches = PriorityHuntNovelDetector.correlate(complete.flows(),List.of(),until);
      assertThat(matches).extracting(PriorityHunt.Match::destinationIp,PriorityHunt.Match::priority)
          .containsExactlyInAnyOrder(tuple(PriorityHuntCorrelator.address(DST).getHostAddress(),"P2"),tuple(unwarned,"P3"));
    }
  }

  @Test void aWarningOnARepeatingServiceKeepsPriorityWhenTheCandidateBudgetReallyOverflows() throws Exception {
    history(SENSOR,SRC,OTHER,1,2,3);
    for (int i=1; i<=35; i++) {
      String uid = "single-" + i;
      wire(from.plusSeconds(i),SENSOR,"10.8.0."+i,DST,uid,443,"SF");
      warning(from.plusSeconds(i+1L),SENSOR,"zeek.notice","notice-"+uid,Map.of("uid",uid));
    }
    for (int pair=1; pair<=33; pair++)
      for (int i=0; i<20; i++)
        wire(from.plusSeconds((pair==33 ? 60 : 180) + 30L*i),SENSOR,SRC,"9.1.1."+pair,
            "member-"+pair+"-"+i,443,"SF");
    warning(from.plusSeconds(361),SENSOR,"zeek.notice","priority",Map.of("uid","member-33-10"));
    flush();

    for (boolean physical : List.of(false,true)) {
      if (physical) { execute(HuntReadModel.install(database,storage.readModel(true))); storage.readModel(true); }
      var result = reader.read(from,until,until);
      assertThat(result.limited()).isTrue();
      assertThat(result.flows()).hasSize(32*20);
      var matches = PriorityHuntNovelDetector.correlate(result.flows(),List.of(),until);
      assertThat(matches).filteredOn(m -> m.priority().equals("P2"))
          .extracting(PriorityHunt.Match::destinationIp).containsExactly("9.1.1.33");
    }
  }

  @Test void aRealWarningParentOverflowOmitsOnlyTheUncertainPair() throws Exception {
    history(SENSOR,SRC,OTHER,1,2,3);
    for (int i=0; i<65; i++) {
      String uid = "busy-receipt-" + i;
      var at = from.plusSeconds(60+20L*i);
      wire(at,SENSOR,SRC,DST,uid,443,"SF");
      warning(at.plusSeconds(1),SENSOR,"zeek.notice","notice-"+uid,Map.of("uid",uid));
    }
    String complete = "8.8.4.4";
    sequence(SRC,complete);
    warning(from.plusSeconds(361),SENSOR,"zeek.notice","complete-notice",Map.of("uid","seq-"+SRC+"-"+complete+"-10"));
    flush();
    var result = reader.read(from,until,until);
    assertThat(result.limited()).isTrue();
    assertThat(result.flows()).hasSize(20).allMatch(flow -> complete.equals(flow.get("dst_ip")));
    assertThat(PriorityHuntNovelDetector.correlate(result.flows(),List.of(),until))
        .extracting(PriorityHunt.Match::priority).containsExactly("P2");
  }

  @Test void anOverflowingPairDoesNotSupplyAPartialSequenceOrHideACompletePair() throws Exception {
    history(SENSOR,SRC,OTHER,1,2,3);
    for (int i = 0; i < 4097; i++)
      wire(from.plusMillis(i),SENSOR,SRC,DST,"busy-"+i,443,"SF");
    warning(from.plusSeconds(5),SENSOR,"zeek.weird","busy-warning",Map.of("uid","busy-1"));
    wire(from.plusSeconds(15),SENSOR,SRC,"8.8.8.8","complete",443,"SF");
    sequence(SRC,"8.8.8.8");
    warning(from.plusSeconds(16),SENSOR,"zeek.notice","good-warning",Map.of("uid","complete","note","Scan::Address_Scan"));
    flush();
    var result = reader.read(from,until,until);
    assertThat(result.limited()).isTrue();
    assertThat(result.historyMissing()).isFalse();
    assertThat(result.flows()).hasSize(21).allMatch(r -> "8.8.8.8".equals(r.get("dst_ip")));
    assertThat(result.flows().stream().filter(r -> r.containsKey("notice_id"))).singleElement().satisfies(r ->
        assertThat(r).containsEntry("connection_uid","complete").containsEntry("notice_kind","zeek.notice")
            .containsEntry("notice_name","Scan::Address_Scan"));
  }

  private void sequence(String src,String dst) {
    for (int i = 0; i < 20; i++) wire(from.plusSeconds(60 + i * 30L),SENSOR,src,dst,"seq-"+src+"-"+dst+"-"+i,443,"SF");
  }

  private void history(String sensor, String src, String dst, int... days) {
    for (int day : days) wire(from.minus(day, ChronoUnit.DAYS),sensor,src,dst,"history-"+sensor+"-"+src+"-"+day,80,"SF");
  }

  private Map<String,Object> wire(Instant at,String sensor,String src,String dst,String uid,int port,String state) {
    return add(at,"SECURITY_ROUTER",sensor,"zeek.conn","event-"+uid+"-"+at.toEpochMilli(),
        Map.of("uid",uid,"id.orig_h",src,"id.resp_h",dst,"id.orig_p",51000,"id.resp_p",port,
            "conn_state",state,"proto","tcp","local_orig",true,"local_resp",false));
  }

  private Map<String,Object> warning(Instant at,String sensor,String kind,String id,Map<String,?> data) {
    return add(at,"SECURITY_ROUTER",sensor,kind,id,data);
  }

  private Map<String,Object> add(Instant at,String sourceType,String sensor,String kind,String id,Map<String,?> data) {
    var payload = new LinkedHashMap<String,Object>();
    payload.put("event_id",id);
    payload.put("log_family","zeek");
    payload.put("raw",Map.of("id",id,"kind",kind,"source",kind.substring(kind.indexOf('.') + 1),"data",data));
    pending.add(Map.of("observed_at",at.toString().replace('T',' ').replace("Z",""),"asset_uid","router-"+sensor,
        "source_type",sourceType,"source_id",sensor,"event_type",kind,"event_json",payload));
    return payload;
  }

  private void flush() throws Exception {
    var body = new StringBuilder("INSERT INTO " + database + ".manager_events FORMAT JSONEachRow\n");
    for (var row : pending) {
      var copy = new LinkedHashMap<String,Object>(row);
      copy.put("event_json",json.writeValueAsString(row.get("event_json")));
      body.append(json.writeValueAsString(copy)).append('\n');
    }
    execute(body.toString());
    pending.clear();
  }

  private void execute(String sql) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(45))
        .header("X-ClickHouse-User","huntqa").header("X-ClickHouse-Key","huntqa-local-only")
        .POST(HttpRequest.BodyPublishers.ofString(sql)).build();
    var response = http.send(request,HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
  }
}
