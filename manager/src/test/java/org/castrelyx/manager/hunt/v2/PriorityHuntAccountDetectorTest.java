package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.*;
import org.castrelyx.manager.asset.Asset;
import org.castrelyx.manager.asset.AssetType;
import org.junit.jupiter.api.Test;

class PriorityHuntAccountDetectorTest {
  private static final Instant START = Instant.parse("2026-05-07T00:00:00Z");
  private static final Instant NOW = START.plusSeconds(3600);
  private static final Asset HOST = new Asset(1, "host-a", "HQ Laptop", AssetType.WINDOWS_HOST,
      "10.0.0.7", "", "", "ACTIVE", START, NOW);
  private static final List<PriorityHunt.Binding> BINDINGS = List.of(new PriorityHunt.Binding("ag-a", "host-a", START));
  private static final String GUID = "{d641c802-c557-4fb3-a7d2-574e090996ec}";
  private static final String SID = "S-1-5-21-100-200-300-1001";
  private static final String LOGIN = "auth.login.success", FAILURE = "auth.login.failure";
  private static final String ASSIGNED = "auth.privilege.assigned", ADDED = "account.privilege.add";
  private static final String SUDO = "auth.privilege.sudo", NETWORK = "process.network";

  private static Map<String,Object> event(String kind, int seconds) {
    var row = new HashMap<String,Object>();
    row.put("at", START.plusSeconds(seconds).toString());
    row.put("id", kind + "-" + seconds);
    row.put("source_id", "ag-a");
    row.put("source_type", "AGENT");
    row.put("observed_asset_uid", "host-a");
    row.put("event_type", kind);
    row.put("actor", "Alice");
    row.put("realm", "ACME");
    row.put("session_id", "0xABC");
    row.put("outcome", "success");
    row.put("raw", "sensitive");
    if (Set.of(LOGIN, FAILURE, ASSIGNED, ADDED).contains(kind)) {
      row.put("provider", "Microsoft-Windows-Security-Auditing");
      row.put("channel", "Security");
      row.put("event_code", switch (kind) {
        case LOGIN -> "4624";
        case FAILURE -> "4625";
        case ASSIGNED -> "4672";
        default -> "4732";
      });
    }
    if (kind.equals(FAILURE)) {
      row.put("outcome", "failure");
      row.put("session_id", "0x0");
    } else if (kind.equals(LOGIN)) {
      row.put("auth_target_sid", SID);
    } else if (kind.equals(ADDED)) {
      row.put("actor", "Admin");
      row.put("session_id", "0xFFFF");
      row.put("member_sid", SID);
      row.put("group_sid", "S-1-5-32-544");
      row.put("outcome", "unknown"); // Native successful group adds in the historical Windows collector.
    } else if (kind.equals(NETWORK)) {
      row.put("actor", "ACME\\alice");
      row.put("provider", "Microsoft-Windows-Sysmon");
      row.put("channel", "Microsoft-Windows-Sysmon/Operational");
      row.put("event_code", "3");
      row.put("src_ip", "10.0.0.7");
      row.put("src_port", 50123);
      row.put("dst_ip", "8.8.4.4");
      row.put("dst_port", 443);
      row.put("protocol", "tcp");
      row.put("initiated", true);
      row.put("process_guid", GUID);
    }
    return row;
  }

  private static List<Map<String,Object>> failures() {
    var rows = new ArrayList<Map<String,Object>>();
    for (int i = 0; i < 5; i++) rows.add(event(FAILURE, 20*i));
    return rows;
  }

  private static List<Map<String,Object>> windows() {
    var rows = failures();
    rows.add(event(LOGIN, 120));
    rows.add(event(ADDED, 125));
    var fresh = event(LOGIN, 126);
    fresh.put("session_id", "0xDDDD");
    rows.add(fresh);
    var network = event(NETWORK, 135);
    network.put("session_id", "0xDDDD");
    rows.add(network);
    return rows;
  }

  private static List<Map<String,Object>> linux() {
    var rows = failures();
    rows.add(event(LOGIN, 120));
    rows.add(event(SUDO, 125));
    rows.add(event(NETWORK, 135));
    for (var row : rows) {
      row.put("actor", "alice");
      row.remove("realm");
      row.remove("event_code");
      row.remove("channel");
      row.remove("provider");
      row.remove("auth_target_sid");
      if (!FAILURE.equals(row.get("event_type"))) row.put("session_id", "83");
    }
    rows.get(6).put("actor", "root"); // Historical Agent actor is the run-as user.
    rows.get(6).put("sudo_caller", "alice");
    rows.get(6).put("sudo_run_as", "root");
    rows.getLast().put("connection_state", "ESTABLISHED");
    return rows;
  }

  private static List<PriorityHunt.Match> scan(List<Map<String,Object>> rows, Instant at) {
    return PriorityHuntAccountDetector.correlate(rows, List.of(HOST), BINDINGS, at);
  }

  private static PriorityHunt.Match only(List<Map<String,Object>> rows) {
    var results = scan(rows, NOW);
    assertThat(results).hasSize(1);
    return results.getFirst();
  }

  @Test void followsTheSameObservationThroughLoginPrivilegeAndAnExternalConnection() {
    var rows = windows();
    var weak = scan(rows, START.plusSeconds(80)).getFirst();
    assertThat(weak.priority()).isEqualTo("P3");
    assertThat(weak.detectionKind()).isEqualTo("ACCOUNT_SEQUENCE");
    assertThat(weak.evidence()).extracting(PriorityHunt.Evidence::kind).containsExactly(FAILURE, FAILURE, FAILURE, FAILURE, FAILURE);
    assertThat(weak.firstSeenAt()).isEqualTo(START);
    assertThat(weak.lastSeenAt()).isEqualTo(START.plusSeconds(80));
    var candidate = scan(rows, START.plusSeconds(120)).getFirst();
    assertThat(candidate.priority()).isEqualTo("P2");
    assertThat(candidate.groupKey()).isEqualTo(weak.groupKey());
    assertThat(candidate.evidence()).extracting(PriorityHunt.Evidence::kind).endsWith(LOGIN);
    var result = only(rows);
    assertThat(result.priority()).isEqualTo("P1");
    assertThat(result.groupKey()).isEqualTo(weak.groupKey());
    assertThat(result.assetUid()).isEqualTo("host-a");
    assertThat(result.subject()).isEqualTo("acme\\alice");
    assertThat(result.flowCount()).isEqualTo(9);
    assertThat(result.flowIds()).hasSize(9).doesNotHaveDuplicates().contains(
        HuntWorkspace.hash("AGENT\0process.network\0ag-a:process.network-135:" + START.plusSeconds(135) + "\0host-a"));
    assertThat(result.evidence()).extracting(PriorityHunt.Evidence::relation).containsOnly("DIRECT");
    assertThat(result.evidence()).extracting(PriorityHunt.Evidence::id).hasSize(9).doesNotHaveDuplicates();
    assertThat(result.evidence().toString()).contains("4732","S-1-5-32-544","새 로그인 세션").doesNotContain("sensitive");
    Collections.reverse(rows);
    assertThat(only(rows)).isEqualTo(result);
  }

  @Test void closesOnlyAfterTheFollowupHorizonAndKeepsTheHighestSupportedPriority() {
    var rows = failures();
    var open = scan(rows, START.plusSeconds(1799)).getFirst();
    assertThat(open.reasons().toString()).contains("추적 중", "00:30:00Z");
    var closed = only(rows);
    assertThat(closed.priority()).isEqualTo("P3");
    assertThat(closed.reasons().toString()).contains("추적 종료", "추가 근거 없음", "00:30:00Z");
    rows.add(event(LOGIN, 300));
    var late = only(rows);
    assertThat(late.groupKey()).isEqualTo(closed.groupKey());
    assertThat(late.priority()).isEqualTo("P2");
    assertThat(late.gaps().toString()).contains("권한", "프로세스");
    assertThat(late.reasons().toString()).contains("추적 종료", "필수 자료 부족");
    rows.getLast().put("at", START.plusSeconds(1801).toString());
    assertThat(only(rows).priority()).isEqualTo("P3");
  }

  @Test void requiresDistinctFailuresFromOneAccountInTenMinutes() {
    for (var change : List.<java.util.function.Consumer<List<Map<String,Object>>>>of(
        rows -> rows.get(0).put("id",rows.get(1).get("id")),
        rows -> { var copy = new HashMap<>(rows.get(1)); copy.put("id","new-wrapper"); rows.set(0,copy); },
        rows -> rows.get(4).put("at", START.plusSeconds(601).toString()),
        rows -> rows.get(4).put("realm","OTHER"),
        rows -> rows.get(4).put("source_id","other"),
        rows -> rows.get(4).put("observed_asset_uid","other"),
        rows -> rows.get(4).put("source_type","SYSLOG"),
        rows -> rows.get(4).put("provider","unrelated"),
        rows -> rows.forEach(row -> row.put("actor","unknown")),
        rows -> rows.forEach(row -> row.put("event_type","system.cpu")))) {
      var rows = failures();
      change.accept(rows);
      assertThat(scan(rows, NOW)).isEmpty();
    }
    var sameMillisecond = failures();
    for (int i = 0; i < 5; i++) {
      sameMillisecond.get(i).put("at", START.toString());
      sameMillisecond.get(i).put("native_event_id","rec-" + i);
    }
    assertThat(only(sameMillisecond).priority()).isEqualTo("P3");
    sameMillisecond.get(4).put("native_event_id","rec-3");
    assertThat(scan(sameMillisecond, NOW)).isEmpty();
  }

  @Test void distinguishesAllocatedPrivilegesAndPreChangeWindowsSessionsFromAnEffectiveGroupChange() {
    var rows = windows();
    rows.remove(7);
    rows.getLast().put("session_id", "0xABC");
    var prior = only(rows);
    assertThat(prior.priority()).isEqualTo("P2");
    assertThat(prior.evidence().getLast().relation()).isEqualTo("CONTEXT");
    assertThat(prior.gaps().toString()).contains("새 로그인 세션");
    rows.set(6, event(ASSIGNED, 125));
    var assigned = only(rows);
    assertThat(assigned.priority()).isEqualTo("P2");
    assertThat(assigned.evidence().toString()).contains("4672", "권한 할당");
    assertThat(assigned.gaps().toString()).contains("4672");
    rows.remove(6);
    assertThat(only(rows).priority()).isEqualTo("P2");
  }

  @Test void verifiesBothAuditedSidsAndTheNewSessionBeforePublishingWindows() {
    for (var edit : List.<java.util.function.Consumer<List<Map<String,Object>>>>of(
        rows -> rows.get(5).remove("auth_target_sid"),
        rows -> rows.get(5).put("session_id",""),
        rows -> rows.get(6).put("group_sid","S-1-5-32-545"),
        rows -> rows.get(6).put("member_sid","S-1-5-21-100-200-300-1002"),
        rows -> rows.get(6).put("event_code","4733"),
        rows -> rows.get(6).put("provider","unrelated"),
        rows -> rows.get(6).put("audit_success",false),
        rows -> rows.get(6).put("outcome","failure"),
        rows -> rows.get(7).put("session_id","0xABC"),
        rows -> rows.get(7).remove("auth_target_sid"),
        rows -> rows.get(7).put("auth_target_sid","S-1-5-21-100-200-300-1002"),
        rows -> rows.get(7).put("channel","Application"),
        rows -> rows.get(7).put("actor","Bob"),
        rows -> rows.get(7).put("at",START.plusSeconds(125).toString()),
        rows -> rows.get(7).put("event_code","4672"),
        rows -> rows.get(7).put("audit_success",false),
        rows -> rows.get(8).put("actor","ACME\\bob"),
        rows -> rows.get(8).put("session_id","0xABC"),
        rows -> rows.get(8).put("at",START.plusSeconds(1801).toString()),
        rows -> rows.get(8).put("initiated",false),
        rows -> rows.get(8).put("connection_state","REJ"),
        rows -> rows.get(8).put("dst_ip","192.168.1.3"),
        rows -> rows.get(8).put("source_id","other"))) {
      var rows = windows();
      edit.accept(rows);
      assertThat(only(rows).priority()).isEqualTo("P2");
    }
    var rows = windows();
    var allocated = event(ASSIGNED, 123);
    rows.add(allocated);
    var result = only(rows);
    assertThat(result.priority()).isEqualTo("P1");
    assertThat(result.evidence()).extracting(PriorityHunt.Evidence::kind).contains(ADDED, ASSIGNED);
  }

  @Test void reconcilesPostChangeNetworkProcessGuidToTheNewSession() {
    var rows = windows();
    rows.getLast().remove("session_id");
    var contextual = only(rows);
    assertThat(contextual.priority()).isEqualTo("P2");
    assertThat(contextual.evidence().getLast().relation()).isEqualTo("CONTEXT");
    var process = event("process.start", 129);
    process.put("process_guid", GUID);
    process.put("session_id", "0xDDDD");
    rows.add(process);
    var verified = only(rows);
    assertThat(verified.priority()).isEqualTo("P1");
    assertThat(verified.groupKey()).isEqualTo(contextual.groupKey());
    assertThat(verified.evidence()).extracting(PriorityHunt.Evidence::kind).contains("process.start");
    assertThat(verified.evidence().getLast().relation()).isEqualTo("DIRECT");
    process.put("session_id","0xABC");
    assertThat(only(rows).priority()).isEqualTo("P2");
  }

  @Test void alternateSpellingsOfOneWindowsLogonIdCannotProveANewSession() {
    var rows = windows();
    rows.get(7).put("session_id","0x0000ABC");
    rows.get(8).put("session_id","0x0000ABC");
    assertThat(only(rows).priority()).isEqualTo("P2");
    rows.get(7).put("session_id","missing-luid");
    rows.get(8).put("session_id","missing-luid");
    assertThat(only(rows).priority()).isEqualTo("P2");
  }

  @Test void aNewWindowsSessionStillProvesTheEarlierGroupChangeAfterAnotherFailureBurst() {
    var rows = windows();
    rows.get(7).put("at",START.plusSeconds(150).toString());
    rows.get(8).put("at",START.plusSeconds(155).toString());
    for (int i = 0; i < 5; i++) rows.add(event(FAILURE,130+i));
    var matches = scan(rows,NOW);
    assertThat(matches).hasSize(2);
    assertThat(matches).filteredOn(m -> m.priority().equals("P1")).singleElement()
        .satisfies(m -> assertThat(m.firstSeenAt()).isEqualTo(START));
    assertThat(matches).filteredOn(m -> m.priority().equals("P2")).singleElement()
        .satisfies(m -> assertThat(m.evidence()).extracting(PriorityHunt.Evidence::kind).doesNotContain(NETWORK));
  }

  @Test void linksSudoByAnExplicitProcessGuidAndVerifiableLoginSession() {
    var rows = linux();
    rows.get(6).remove("session_id");
    rows.get(6).put("process_guid",GUID);
    rows.get(7).remove("session_id");
    rows.get(7).put("actor","root");
    var process = event("process.start",123);
    process.remove("realm");
    process.put("actor","alice");
    process.put("process_guid",GUID);
    process.put("session_id","83");
    rows.add(process);
    var result = only(rows);
    assertThat(result.priority()).isEqualTo("P1");
    assertThat(result.evidence()).extracting(PriorityHunt.Evidence::relation).containsOnly("DIRECT");
    assertThat(PriorityHuntAccountDetector.verifiedP1(result)).isTrue();
    rows.get(6).remove("process_guid");
    assertThat(only(rows).priority()).isEqualTo("P2");
  }

  @Test void laterAttemptsOnAnotherAddressRemainAvailableForTheSameAccountFollowup() {
    var rows = failures();
    rows.forEach(row -> row.put("src_ip","10.0.0.1"));
    var seed = only(rows);
    for (int i = 0; i < 5; i++) {
      var attempt = event(FAILURE,90 + i*10);
      attempt.put("src_ip","10.0.0.2");
      rows.add(attempt);
    }
    var login = event(LOGIN,150);
    login.put("src_ip","10.0.0.2");
    rows.add(login);
    var result = only(rows);
    assertThat(result.priority()).isEqualTo("P2");
    assertThat(result.groupKey()).isEqualTo(seed.groupKey());
    assertThat(result.evidence()).extracting(PriorityHunt.Evidence::id).contains("auth.login.failure-90");
  }

  @Test void requiresSuccessfulSudoByTheCallerAsRootAndDirectExternalProcessEvidence() {
    var rows = linux();
    var good = only(rows);
    assertThat(good.subject()).isEqualTo("alice");
    assertThat(good.priority()).isEqualTo("P1");
    assertThat(good.evidence().toString()).contains("root", "sudo");
    for (var edit : List.<java.util.function.Consumer<List<Map<String,Object>>>>of(
        r -> r.get(6).put("sudo_caller","bob"),
        r -> {r.get(6).remove("sudo_caller"); r.get(6).put("actor","alice");},
        r -> r.get(6).put("sudo_run_as","bob"),
        r -> r.get(6).put("outcome","failure"),
        r -> r.get(6).put("session_id","84"),
        r -> r.get(6).remove("session_id"),
        r -> r.get(7).remove("session_id"),
        r -> r.get(7).put("session_id","84"))) {
      var changed = linux();
      edit.accept(changed);
      assertThat(only(changed).priority()).isEqualTo("P2");
    }
  }

  @Test void initiatedTcpAttemptWithoutEstablishedStateCannotCompleteASudoIncident() {
    var rows = linux();
    rows.getLast().remove("connection_state");
    assertThat(only(rows).priority()).isEqualTo("P2");
    assertThat(only(rows).evidence()).extracting(PriorityHunt.Evidence::kind).doesNotContain(NETWORK);
  }

  @Test void anEventNumberFromAnotherProviderCannotStandInForSysmonNetworkConnect() {
    var rows = windows();
    var event = rows.getLast();
    event.put("provider", "Other-Network-Provider");
    assertThat(only(rows).priority()).isEqualTo("P2");
    event.remove("provider");
    event.put("channel", "Application");
    assertThat(only(rows).priority()).isEqualTo("P2");
    event.put("provider", "Microsoft-Windows-Sysmon");
    event.put("channel", "Microsoft-Windows-Sysmon/Operational");
    event.put("event_code", "1");
    assertThat(only(rows).priority()).isEqualTo("P2");
  }

  @Test void excludesTheUnrelatedOriginAndKeepsAmbiguousHostTrafficOutOfBothAccountTimelines() {
    var rows = windows();
    for (int i = 0; i <= 5; i++) rows.get(i).put("src_ip","10.0.0.2");
    var other = event(LOGIN, 100);
    other.put("src_ip","10.0.0.3");
    rows.add(other);
    assertThat(only(rows).evidence()).extracting(PriorityHunt.Evidence::id).doesNotContain(other.get("id").toString());
    rows = linux();
    var second = linux();
    second.removeLast();
    second.forEach(row -> { row.put("actor","bob"); row.put("id","bob-" + row.get("id")); });
    second.get(6).put("sudo_caller","bob");
    rows.addAll(second);
    rows.get(7).remove("actor");
    rows.get(7).remove("session_id");
    assertThat(scan(rows, NOW)).hasSize(2).allSatisfy(m -> {
      assertThat(m.priority()).isEqualTo("P2");
      assertThat(m.evidence()).extracting(PriorityHunt.Evidence::kind).doesNotContain(NETWORK);
    });
  }

  @Test void emitsAnAttributionCorrectionForTheSameStrongObservationWhenBindingsConflict() {
    var rows = windows();
    var strong = only(rows);
    var overlapping = new ArrayList<>(BINDINGS);
    overlapping.add(new PriorityHunt.Binding("ag-a","host-b", START.plusSeconds(125)));
    var corrected = PriorityHuntAccountDetector.correlate(rows, List.of(HOST), overlapping, NOW).getFirst();
    assertThat(corrected.groupKey()).isEqualTo(strong.groupKey());
    assertThat(corrected.priority()).isEqualTo("P2");
    assertThat(corrected.attribution()).isEqualTo("AMBIGUOUS");
    assertThat(corrected.candidateAssets()).containsExactlyInAnyOrder("host-a", "host-b");
    assertThat(corrected.assetUid()).isNull();
  }

  @Test void publicationRecognizesOnlyVersionedVerifiedAccountChains() {
    var m = only(windows());
    assertThat(PriorityHuntAccountDetector.verifiedP1(m)).isTrue();
    assertThat(PriorityHuntAccountDetector.verifiedP1(only(linux()))).isTrue();
    var legacy = new PriorityHunt.Match("old-key", m.title(), m.assetUid(), m.assetName(), m.sourceIp(), m.destinationIp(),
        m.observer(), "P1", m.confidence(), m.firstSeenAt(), m.lastSeenAt(), m.flowCount(), m.reasons(), m.gaps(),
        m.evidence(), m.flowIds(), m.detectionKind(), m.subjectType(), m.subject(), m.attribution(), m.candidateAssets());
    assertThat(PriorityHuntAccountDetector.verifiedP1(legacy)).isFalse();
    var noRenewal = m.evidence().stream().filter(e -> !e.id().equals("auth.login.success-126")).toList();
    assertThat(PriorityHuntAccountDetector.verifiedP1(m.withEvidence(noRenewal, List.of()))).isFalse();
  }
}
