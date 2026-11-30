package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.castrelyx.manager.asset.Asset;
import org.castrelyx.manager.asset.AssetType;
import org.junit.jupiter.api.Test;

class PriorityHuntCorrelatorTest {
  private static final Instant START = Instant.parse("2026-05-04T11:55:00Z");
  private static final Instant AS_OF = START.plusSeconds(3600);
  private static final String DEST = "8.8.4.4";
  private static final PriorityHunt.Indicator IOC =
      new PriorityHunt.Indicator("ioc-1", DEST, "soc-feed", 85, START.minusSeconds(60), null, AS_OF.plusSeconds(90));
  private static final List<PriorityHunt.Binding> BINDINGS = List.of(
      new PriorityHunt.Binding("endpoint-a", "a", START),
      new PriorityHunt.Binding("endpoint-b", "b", START.minusSeconds(300)));

  private static Asset asset(String uid) {
    return new Asset(1, uid, "Host " + uid, AssetType.WINDOWS_HOST, "10.0.0.5", "", "", "ACTIVE", null, null);
  }

  private static Map<String, Object> flow(int sequence, long seconds) {
    var row = new HashMap<String, Object>();
    row.put("at", START.plusSeconds(seconds).toString());
    row.put("id", "router-event-" + sequence);
    row.put("event_type", "zeek.conn");
    row.put("source_type", "SECURITY_ROUTER");
    row.put("source_id", "edge-west");
    row.put("observed_asset_uid", "router-inventory-uid");
    row.put("src_ip", "10.0.0.5");
    row.put("dst_ip", DEST);
    row.put("src_port", 35000d + sequence);
    row.put("dst_port", 443d);
    row.put("protocol", "tcp");
    row.put("connection_uid", "C" + sequence);
    row.put("connection_state", "SF");
    return row;
  }

  private static List<Map<String, Object>> regular(int count) {
    var rows = new ArrayList<Map<String, Object>>();
    for (int i = 0; i < count; i++) rows.add(flow(i, 30L * i));
    return rows;
  }

  private static Map<String, Object> agent(int sequence, long seconds, String uid) {
    var row = flow(sequence, seconds);
    row.put("id", "agent-event-" + uid + "-" + sequence);
    row.put("source_type", "AGENT");
    row.put("source_id", "endpoint-" + uid);
    row.put("event_type", "process.network");
    row.put("observed_asset_uid", uid);
    row.put("process_id", "{process-guid}");
    row.put("process_name", "C:\\PrivateDirectory\\worker.exe");
    row.put("command_line", "worker.exe --secret=hidden");
    return row;
  }

  private static List<PriorityHunt.Match> matches(List<Map<String, Object>> rows) {
    return PriorityHuntCorrelator.correlate(rows, List.of(IOC), List.of(asset("a"), asset("b")), BINDINGS, AS_OF);
  }

  private static void warn(Map<String,Object> flow) {
    flow.put("notice_id", "router-warning");
    flow.put("notice_kind", "zeek.weird");
    flow.put("notice_name", "example_warning");
    flow.put("notice_at", flow.get("at"));
  }

  @Test void novelDestinationKeepsTheMiddleWireAndItsWarningTogetherWithoutClaimingAnIocOrEndpoint() {
    var rows = regular(20);
    warn(rows.get(11));
    rows.addAll(new ArrayList<>(rows));
    var match = PriorityHuntNovelDetector.correlate(rows, List.of(), AS_OF).getFirst();
    assertThat(match.detectionKind()).isEqualTo("NEW_DESTINATION_PERIODIC");
    assertThat(match.priority()).isEqualTo("P2");
    assertThat(match.assetUid()).isNull();
    assertThat(match.flowCount()).isEqualTo(20);
    assertThat(match.flowIds()).hasSize(20).doesNotHaveDuplicates();
    assertThat(match.evidence()).extracting(PriorityHunt.Evidence::kind)
        .containsOnly("zeek.conn", "zeek.weird");
    var wire = match.evidence().stream().filter(e -> e.id().equals("router-event-11")).findFirst().orElseThrow();
    assertThat(match.evidence()).filteredOn(e -> e.id().equals("router-warning")).singleElement().satisfies(e -> {
      assertThat(e.kind()).isEqualTo("zeek.weird");
      assertThat(e.relation()).isEqualTo("DERIVED");
      assertThat(e.originId()).isEqualTo(wire.originId());
      assertThat(e.summary()).contains("C11", "example_warning");
    });
    Collections.reverse(rows);
    assertThat(PriorityHuntNovelDetector.correlate(rows, List.of(), AS_OF)).containsExactly(match);
    rows.forEach(row -> row.put("dst_ip","::ffff:" + DEST));
    assertThat(PriorityHuntNovelDetector.correlate(rows, List.of(IOC), AS_OF)).isEmpty();
  }

  @Test void anUncorroboratedPeriodicDestinationRemainsAnObservationUntilItsOwnWarningArrives() {
    var rows = regular(20);
    var observed = PriorityHuntNovelDetector.correlate(rows, List.of(), AS_OF);
    assertThat(observed).singleElement().satisfies(m -> {
      assertThat(m.priority()).isEqualTo("P3");
      assertThat(m.flowCount()).isEqualTo(20);
      assertThat(m.evidence()).extracting(PriorityHunt.Evidence::kind).containsOnly("zeek.conn");
      assertThat(m.gaps()).anyMatch(g -> g.contains("경고"));
    });
    var outside = flow(21, 3590);
    warn(outside);
    rows.add(outside);
    assertThat(PriorityHuntNovelDetector.correlate(rows, List.of(), AS_OF)).isEqualTo(observed);
    warn(rows.get(3));
    rows.get(3).put("connection_state", "REJ");
    assertThat(PriorityHuntNovelDetector.correlate(rows, List.of(), AS_OF)).isEmpty();
    rows.get(3).put("connection_state", "SF");
    rows.get(3).put("notice_at", AS_OF.plusSeconds(1).toString());
    assertThat(PriorityHuntNovelDetector.correlate(rows, List.of(), AS_OF)).isEqualTo(observed);
    rows.get(3).put("notice_at", rows.get(3).get("at"));
    rows.get(3).put("notice_kind", "process.network");
    assertThat(PriorityHuntNovelDetector.correlate(rows, List.of(), AS_OF)).isEqualTo(observed);
    rows.get(3).put("notice_kind", "zeek.notice");
    for (var name : List.of("CaptureLoss::Too_Little_Traffic", "CaptureLoss::Too_Much_Loss", "PacketFilter::Dropped_Packets")) {
      rows.get(3).put("notice_name", name);
      assertThat(PriorityHuntNovelDetector.correlate(rows, List.of(), AS_OF)).isEqualTo(observed);
    }
    rows.get(3).put("notice_name", "Scan::Address_Scan");
    assertThat(PriorityHuntNovelDetector.correlate(rows, List.of(), AS_OF)).singleElement().satisfies(m -> {
      assertThat(m.groupKey()).isEqualTo(observed.getFirst().groupKey());
      assertThat(m.priority()).isEqualTo("P2");
    });
  }

  @Test
  void correlatesAcrossClockBoundaryWithDirectProcessEvidenceAndStableBoundedReferences() {
    var rows = regular(21);
    rows.add(agent(2, 65, "a"));
    var match = matches(rows).getFirst();
    assertThat(match.assetUid()).isEqualTo("a");
    assertThat(match.priority()).isEqualTo("P1");
    assertThat(match.confidence()).isEqualTo("HIGH");
    assertThat(match.flowCount()).isEqualTo(21);
    assertThat(match.flowIds()).hasSize(21).doesNotHaveDuplicates();
    assertThat(match.evidence().size()).isLessThan(21);
    assertThat(match.evidence()).extracting(PriorityHunt.Evidence::id)
        .contains("ioc-1", "router-event-0", "router-event-20", "agent-event-a-2");
    assertThat(match.evidence()).extracting(PriorityHunt.Evidence::originId)
        .contains("edge-west:router-event-0:" + START, "endpoint-a:agent-event-a-2:" + START.plusSeconds(65));
    assertThat(match.evidence().toString()).contains("worker.exe", "soc-feed", AS_OF.plusSeconds(90).toString())
        .doesNotContain("PrivateDirectory", "hidden");
    Collections.reverse(rows);
    assertThat(matches(rows)).containsExactly(match);
  }

  @Test
  void managementIpAndRouterAssetDoNotIdentifyEndpointEvenIfSourceSeverityIsHigh() {
    var rows = regular(20);
    rows.forEach(row -> row.put("severity", "CRITICAL"));
    var match = matches(rows).getFirst();
    assertThat(match.assetUid()).isNull();
    assertThat(match.priority()).isEqualTo("P2");
    assertThat(match.confidence()).isEqualTo("MEDIUM");
    assertThat(match.gaps()).isNotEmpty();
    assertThat(match.reasons()).hasSizeGreaterThanOrEqualTo(2);
  }

  @Test
  void receiverOrExplicitlyBlockedAgentCannotConfirmTheSendingAsset() {
    var rows = regular(21);
    var receiver = agent(1,30,"a");
    receiver.put("initiated",false);
    var denied = agent(2,60,"a");
    denied.put("initiated",true);
    denied.put("outcome","denied");
    rows.addAll(List.of(receiver, denied));
    var match = matches(rows).getFirst();
    assertThat(match.priority()).isEqualTo("P2");
    assertThat(match.assetUid()).isNull();
    assertThat(match.evidence()).extracting(PriorityHunt.Evidence::kind).doesNotContain("process.network");
  }

  @Test
  void rejectsReplayMirrorDeniedAndIrregularTraffic() {
    var rows = regular(19);
    rows.add(rows.getFirst());
    var mirror = new HashMap<>(rows.getLast());
    mirror.put("connection_uid", "mirror-uid");
    mirror.put("id", "mirror-event");
    rows.add(mirror);
    var replay = new HashMap<>(rows.getFirst());
    replay.put("at", START.plusSeconds(570).toString());
    replay.put("id", "replayed-under-new-id");
    rows.add(replay);
    var refused = flow(20, 570);
    refused.put("connection_state", "REJ");
    refused.put("bytes_received", 54);
    rows.add(refused);
    rows.add(agent(19, 570, "a"));
    assertThat(matches(rows)).isEmpty();
    var sporadic = regular(30);
    for (int i = 0; i < sporadic.size(); i++)
      sporadic.get(i).put("at", START.plusSeconds((i / 2) * 100 + i % 2).toString());
    assertThat(matches(sporadic)).isEmpty();
  }

  @Test
  void rejectsUnprovenDirectionAndPrivateOrSpecialDestinations() {
    var rows = regular(20);
    rows.forEach(row -> row.put("local_resp", true));
    assertThat(matches(rows)).isEmpty();
    rows.forEach(row -> { row.remove("local_resp"); row.put("src_ip", "1.1.1.1"); });
    assertThat(matches(rows)).isEmpty();
    rows.forEach(row -> row.put("local_orig", true));
    assertThat(matches(rows)).hasSize(1);
    for (String special : List.of("100.64.0.1", "10.1.1.1", "0.0.0.0", "224.0.0.1", "169.254.1.1", "::1", "fc01::9", "localhost")) {
      rows.forEach(row -> row.put("dst_ip", special));
      var indicator = new PriorityHunt.Indicator("x", special, "feed", 80, START, null, null);
      assertThat(PriorityHuntCorrelator.correlate(rows, List.of(indicator), List.of(), List.of(), AS_OF)).isEmpty();
    }
  }

  @Test
  void enforcesIndicatorAvailabilityAndEventValidityButSupportsExplicitRetrospectiveReview() {
    var rows = regular(20);
    var fresh = new PriorityHunt.Indicator("x", DEST, "feed", 80, AS_OF, null, null);
    var retrospective = PriorityHuntCorrelator.correlate(rows, List.of(fresh), List.of(), List.of(), AS_OF);
    assertThat(retrospective).hasSize(1);
    assertThat(retrospective.getFirst().reasons().toString()).contains("소급");
    for (var indicator : List.of(
        new PriorityHunt.Indicator("future", DEST, "feed", 80, AS_OF.plusSeconds(1), null, null),
        new PriorityHunt.Indicator("expired", DEST, "feed", 80, START, null, AS_OF),
        new PriorityHunt.Indicator("starts-later", DEST, "feed", 80, AS_OF, START.plusSeconds(1), null))) {
      assertThat(PriorityHuntCorrelator.correlate(rows, List.of(indicator), List.of(), List.of(), AS_OF)).isEmpty();
    }
  }

  @Test
  void sharedOrUnverifiedAssetAndLateOrDifferentTupleCannotRaisePriority() {
    var rows = regular(20);
    rows.add(agent(0, 6, "a"));
    rows.add(agent(99, 30, "a"));
    rows.add(agent(3, 90, "unknown"));
    assertThat(matches(rows).getFirst().assetUid()).isNull();
    rows = regular(20);
    rows.add(agent(2, 60, "a"));
    rows.add(agent(2, 61, "b"));
    var ambiguous = matches(rows).getFirst();
    assertThat(ambiguous.assetUid()).isNull();
    assertThat(ambiguous.gaps()).contains(PriorityHuntCorrelator.ATTRIBUTION_CONFLICT);
    assertThat(ambiguous.priority()).isEqualTo("P2");
  }

  @Test
  void canonicalizesV6AndV4MappedAddressesAcrossIndicatorRouterAndProcess() {
    var rows = regular(20);
    rows.forEach(row -> { row.put("src_ip", "fd10::5"); row.put("dst_ip", "2606:4700:4700:0:0:0:0:1111"); });
    var endpoint = agent(0, 0, "a");
    endpoint.put("src_ip", "fd10:0:0:0:0:0:0:5");
    endpoint.put("dst_ip", "2606:4700:4700::1111");
    rows.add(endpoint);
    var v6 = new PriorityHunt.Indicator("v6", "2606:4700:4700::1111", "feed", 80, START, null, null);
    assertThat(PriorityHuntCorrelator.correlate(rows, List.of(v6), List.of(asset("a")), BINDINGS, AS_OF))
        .extracting(PriorityHunt.Match::assetUid).containsExactly("a");
    rows = regular(20);
    rows.forEach(row -> row.put("dst_ip", "::ffff:8.8.4.4"));
    assertThat(matches(rows)).hasSize(1);
  }

  @Test
  void ambiguousSameTupleAcrossSensorsAndPartialCorroborationRemainVisible() {
    var rows = regular(20);
    rows.add(agent(2, 60, "a"));
    assertThat(matches(rows).getFirst().gaps().toString()).contains("1/20");
    var second = flow(2, 59);
    second.put("source_id", "second-router");
    rows.add(second);
    var match = matches(rows).getFirst();
    assertThat(match.assetUid()).isNull();
    assertThat(match.gaps()).contains(PriorityHuntCorrelator.ATTRIBUTION_CONFLICT);
  }

  @Test
  void mismatchedMissingAmbiguousOrPostEventSourceBindingsCannotAttributeAnEndpoint() {
    var rows = regular(20);
    rows.add(agent(2, 60, "a"));
    var inventory = List.of(asset("a"), asset("b"));
    var valid = new PriorityHunt.Binding("endpoint-a", "a", START.plusSeconds(60));
    assertThat(PriorityHuntCorrelator.correlate(rows, List.of(IOC), inventory, List.of(valid), AS_OF))
        .extracting(PriorityHunt.Match::assetUid).containsExactly("a");
    for (var bindings : List.of(
        List.<PriorityHunt.Binding>of(),
        List.of(new PriorityHunt.Binding("endpoint-b", "a", START)),
        List.of(new PriorityHunt.Binding("endpoint-a", "b", START)),
        List.of(new PriorityHunt.Binding("endpoint-a", "a", START.plusSeconds(61))),
        List.of(new PriorityHunt.Binding("endpoint-a", "a", null)),
        List.of(valid, new PriorityHunt.Binding("endpoint-a", "b", START)))) {
      var result = PriorityHuntCorrelator.correlate(rows, List.of(IOC), inventory, bindings, AS_OF).getFirst();
      assertThat(result.assetUid()).isNull();
      assertThat(result.priority()).isEqualTo("P2");
      assertThat(result.evidence()).extracting(PriorityHunt.Evidence::kind).doesNotContain("process.network");
    }
    rows.getLast().put("observed_asset_uid", "endpoint-a");
    assertThat(PriorityHuntCorrelator.correlate(rows, List.of(IOC), inventory, List.of(valid), AS_OF).getFirst().assetUid()).isNull();
  }

  @Test
  void historicalReplayDoesNotTreatLaterSourceReassignmentAsConflictingEvidence() {
    var rows = regular(20);
    rows.add(agent(2, 60, "a"));
    var inventory = List.of(asset("a"), asset("b"));
    var original = new PriorityHunt.Binding("endpoint-a", "a", START);
    var later = new PriorityHunt.Binding("endpoint-a", "b", START.plusSeconds(900));
    var initial = PriorityHuntCorrelator.correlate(rows, List.of(IOC), inventory, List.of(original),
        START.plusSeconds(600)).getFirst();
    assertThat(initial.assetUid()).isEqualTo("a");
    var replay = PriorityHuntCorrelator.correlate(rows, List.of(IOC), inventory, List.of(later), AS_OF).getFirst();
    assertThat(replay.groupKey()).isEqualTo(initial.groupKey());
    assertThat(replay.assetUid()).isNull();
    assertThat(replay.priority()).isEqualTo("P2");
    assertThat(replay.gaps()).isNotEmpty().doesNotContain(PriorityHuntCorrelator.ATTRIBUTION_CONFLICT);
    var withHistory = PriorityHuntCorrelator.correlate(rows, List.of(IOC), inventory, List.of(original, later), AS_OF).getFirst();
    assertThat(withHistory.assetUid()).isEqualTo("a");
    var concurrent = new PriorityHunt.Binding("endpoint-a", "b", START.plusSeconds(60));
    var competing = PriorityHuntCorrelator.correlate(rows, List.of(IOC), inventory, List.of(original, concurrent), AS_OF).getFirst();
    assertThat(competing.gaps()).contains(PriorityHuntCorrelator.ATTRIBUTION_CONFLICT);
    var expiredAtObservation = new PriorityHunt.Binding("endpoint-a", "b", START, START.plusSeconds(60));
    var withoutOverlap = PriorityHuntCorrelator.correlate(rows, List.of(IOC), inventory, List.of(expiredAtObservation, original), AS_OF).getFirst();
    assertThat(withoutOverlap.assetUid()).isEqualTo("a");
  }

  @Test
  void separateSensorsAndDistantEpisodesNeverPoolCountsOrAttribution() {
    var rows = regular(19);
    var otherSensor = flow(19, 570);
    otherSensor.put("source_id", "edge-east");
    rows.add(otherSensor);
    assertThat(matches(rows)).isEmpty();
    rows = regular(20);
    rows.add(agent(0, 0, "a"));
    for (int i = 0; i < 20; i++) rows.add(flow(20 + i, 2940L + i * 30L));
    var episodes = matches(rows);
    assertThat(episodes).hasSize(2);
    assertThat(episodes).extracting(PriorityHunt.Match::assetUid).containsExactlyInAnyOrder(null, "a");
    assertThat(episodes).extracting(PriorityHunt.Match::flowCount).containsOnly(20);
    assertThat(episodes.getFirst().groupKey()).isEqualTo(episodes.getLast().groupKey());
  }
}
