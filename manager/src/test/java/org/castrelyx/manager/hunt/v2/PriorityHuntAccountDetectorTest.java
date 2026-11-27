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
  private static final List<PriorityHunt.Binding> BINDINGS = List.of(
      new PriorityHunt.Binding("ag-a", "host-a", START));
  private static final String GUID = "{d641c802-c557-4fb3-a7d2-574e090996ec}";

  private static Map<String, Object> event(String kind, int seconds) {
    var row = new HashMap<String, Object>();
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
    if (kind.endsWith("failure")) {
      row.put("outcome", "failure");
      row.put("session_id", "0x0");
    }
    if (kind.startsWith("auth.")) {
      row.put("provider","Microsoft-Windows-Security-Auditing");
      row.put("channel","Security");
      row.put("event_code",switch (kind) {
        case "auth.login.failure" -> "4625";
        case "auth.login.success" -> "4624";
        default -> "4672";
      });
    }
    if (kind.equals("process.network")) {
      row.put("actor", "ACME\\alice");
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

  private static List<Map<String, Object>> chain() {
    var rows = new ArrayList<Map<String, Object>>();
    for (int i = 0; i < 5; i++) rows.add(event("auth.login.failure", 20*i));
    rows.add(event("auth.login.success", 120));
    rows.add(event("auth.privilege.assigned", 125));
    rows.add(event("process.network", 135));
    return rows;
  }

  private static List<PriorityHunt.Match> scan(List<Map<String, Object>> rows) {
    return PriorityHuntAccountDetector.correlate(rows, List.of(HOST), BINDINGS, NOW);
  }

  @Test void followsOneBoundAccountAndSessionInEventTimeAndReportsEachDistinctObservation() {
    var rows = chain();
    var result = scan(rows).getFirst();
    assertThat(result.assetUid()).isEqualTo("host-a");
    assertThat(result.priority()).isEqualTo("P1");
    assertThat(result.firstSeenAt()).isEqualTo(START);
    assertThat(result.flowCount()).isEqualTo(8);
    assertThat(result.flowIds()).hasSize(8).doesNotHaveDuplicates();
    assertThat(result.flowIds()).contains(HuntWorkspace.hash("AGENT\0process.network\0ag-a:process.network-135:"
        + START.plusSeconds(135) + "\0host-a"));
    assertThat(result.evidence()).extracting(PriorityHunt.Evidence::id).hasSize(8).doesNotHaveDuplicates();
    assertThat(result.evidence()).extracting(PriorityHunt.Evidence::relation).containsOnly("DIRECT");
    assertThat(result.evidence().toString()).contains("4672").doesNotContain("sensitive");
    Collections.reverse(rows);
    assertThat(scan(rows)).containsExactly(result);
  }

  @Test void unrelatedIncompleteUnorderedOrFailedStagesDoNotMakeACase() {
    for (var edit : List.<java.util.function.Consumer<List<Map<String,Object>>>>of(
        rows -> rows.get(0).put("id", rows.get(1).get("id")),
        rows -> { var mirror = new HashMap<>(rows.get(1)); mirror.put("id","new-wrapper"); rows.set(0, mirror); },
        rows -> rows.get(0).put("at", START.minusSeconds(521).toString()),
        rows -> rows.get(7).put("at", START.plusSeconds(1801).toString()),
        rows -> rows.get(6).put("at", START.plusSeconds(120).toString()),
        rows -> rows.get(6).put("outcome", "failure"),
        rows -> rows.get(6).put("provider", "unrelated"),
        rows -> rows.get(5).put("channel", "Application"),
        rows -> rows.get(4).put("provider", "unrelated"),
        rows -> rows.get(6).put("event_type", "account.privilege.add"),
        rows -> rows.get(6).put("session_id", "0xfeed"),
        rows -> rows.get(4).put("realm", "OTHER"),
        rows -> rows.get(7).put("actor", "ACME\\bob"),
        rows -> rows.get(7).put("initiated", false),
        rows -> rows.get(7).put("connection_state", "REJ"),
        rows -> rows.get(7).put("dst_ip", "192.168.1.3"),
        rows -> rows.get(7).put("source_id","other"),
        rows -> rows.get(5).put("source_type","SYSLOG"),
        rows -> rows.get(5).put("observed_asset_uid","other"),
        rows -> rows.forEach(row -> row.put("actor","unknown")),
        rows -> rows.forEach(row -> row.put("actor","root")),
        rows -> rows.forEach(row -> row.put("event_type","system.cpu")))) {
      var rows = chain();
      edit.accept(rows);
      assertThat(scan(rows)).isEmpty();
    }
    assertThat(PriorityHuntAccountDetector.correlate(chain(), List.of(HOST),
        List.of(new PriorityHunt.Binding("ag-a","host-a",START.plusSeconds(1))),NOW)).isEmpty();
  }

  @Test void distinguishesAccountAndHostContextFromAProcessGuidAndLoginSessionBridge() {
    var rows = chain();
    rows.getLast().remove("session_id");
    var contextual = scan(rows).getFirst();
    assertThat(contextual.priority()).isEqualTo("P2");
    assertThat(contextual.evidence().getLast().relation()).isEqualTo("CONTEXT");
    assertThat(contextual.gaps()).isNotEmpty();
    var process = event("process.start", 126);
    process.put("process_guid", GUID);
    rows.add(process);
    var direct = scan(rows).getFirst();
    assertThat(direct.priority()).isEqualTo("P1");
    assertThat(direct.groupKey()).isEqualTo(contextual.groupKey());
    assertThat(direct.evidence()).extracting(PriorityHunt.Evidence::kind).contains("process.start");
    assertThat(direct.evidence().getLast().relation()).isEqualTo("DIRECT");
  }

  @Test void refusesToAttachAnonymousOutboundConnectionToEitherOfTwoActiveAccounts() {
    var rows = chain();
    var second = chain();
    second.removeLast();
    second.forEach(row -> { row.put("actor","Bob"); row.put("id","bob-" + row.get("id")); });
    rows.addAll(second);
    var network = rows.get(7);
    network.remove("actor");
    network.remove("realm");
    network.remove("session_id");
    assertThat(scan(rows)).isEmpty();
  }

  @Test void matchesAuditedAdditionOfTheLoggedInMemberToAPrivilegedGroupIndependentlyOfTheAdmin() {
    var rows = chain();
    String memberSid = "S-1-5-21-100-200-300-1001";
    rows.get(5).put("auth_target_sid", memberSid);
    rows.get(5).put("event_code","4624");
    rows.get(5).put("provider","Microsoft-Windows-Security-Auditing");
    var addition = rows.get(6);
    addition.put("event_type","account.privilege.add");
    addition.put("event_code","4732");
    addition.put("provider","Microsoft-Windows-Security-Auditing");
    addition.put("channel","Security");
    // Existing collector records preserve the default outcome for these completed native audit events.
    addition.put("outcome","unknown");
    addition.put("actor","Admin");
    addition.put("session_id","0xFFFF");
    addition.put("member_sid",memberSid);
    addition.put("group_sid","S-1-5-32-544");
    var positive = scan(rows).getFirst();
    assertThat(positive.priority()).isEqualTo("P1");
    assertThat(positive.subject()).isEqualTo("acme\\alice");
    assertThat(positive.evidence().toString()).contains("4732","S-1-5-32-544");
    var admin = new ArrayList<Map<String,Object>>();
    rows.forEach(row -> admin.add(new HashMap<>(row)));
    admin.forEach(row -> row.put("actor","Administrator"));
    assertThat(scan(admin).getFirst().subject()).isEqualTo("acme\\administrator");
    admin.getLast().remove("session_id");
    assertThat(scan(admin)).isEmpty();
    rows.add(event("auth.privilege.assigned",123));
    assertThat(scan(rows).getFirst().evidence()).extracting(PriorityHunt.Evidence::kind).contains("account.privilege.add");
    rows.removeLast();
    for (var change : Map.of("group_sid","S-1-5-32-545","member_sid", "S-1-5-21-100-200-300-1002",
        "event_code","4733","outcome","failure","provider","unrelated","audit_success","false").entrySet()) {
      Object prior = addition.put(change.getKey(),change.getValue());
      assertThat(scan(rows)).isEmpty();
      addition.put(change.getKey(),prior);
    }
    rows.get(5).remove("auth_target_sid");
    assertThat(scan(rows)).isEmpty();
    rows.get(5).put("auth_target_sid",memberSid);
    rows.get(5).put("event_code","unrelated");
    assertThat(scan(rows)).isEmpty();
  }

  @Test void creditsTheSudoCallerOnlyWhenSuccessfulExecutionAsRootIsEstablished() {
    var rows = chain();
    rows.forEach(row -> { row.put("actor","alice"); row.remove("session_id"); row.remove("realm");
      row.remove("event_code"); row.remove("provider"); row.remove("channel"); });
    var sudo = rows.get(6);
    sudo.put("event_type","auth.privilege.sudo");
    sudo.put("actor","root"); // Agent's historical USER= extraction returns the run-as user.
    sudo.put("sudo_caller","alice");
    sudo.put("sudo_run_as","root");
    var result = scan(rows).getFirst();
    assertThat(result.subject()).isEqualTo("alice");
    assertThat(result.priority()).isEqualTo("P2");
    assertThat(result.evidence().toString()).contains("sudo");
    sudo.put("sudo_caller","bob");
    assertThat(scan(rows)).isEmpty();
    sudo.put("actor","alice");
    sudo.remove("sudo_caller");
    assertThat(scan(rows)).isEmpty();
    sudo.put("sudo_caller","alice");
    sudo.put("sudo_run_as","bob");
    assertThat(scan(rows)).isEmpty();
  }

  @Test void aLoginFromADifferentOriginDoesNotConsumeTheOtherOriginsFailedAttempts() {
    var rows = chain();
    for (int i = 0; i <= 5; i++) rows.get(i).put("src_ip","10.0.0.2");
    var unrelated = event("auth.login.success",100);
    unrelated.put("src_ip","10.0.0.3");
    rows.add(unrelated);
    assertThat(scan(rows)).hasSize(1);
    assertThat(scan(rows).getFirst().evidence()).extracting(PriorityHunt.Evidence::id).doesNotContain(unrelated.get("id").toString());
  }
}
