package org.castrelyx.manager.hunt.v2;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.castrelyx.manager.telemetry.CanonicalTelemetryRecord;

/** Synthetic Agent event payloads. Times identify original records across delayed delivery and replay. */
final class AutonomousAccountRecords {
  static final String LINUX = "qa-linux";
  static final String WINDOWS = "qa-windows";
  private static final String SID = "S-1-5-21-100-200-300-1001";
  private static final String OLD_SESSION = "0x2234";
  private static final String NEW_SESSION = "0x7789";
  private static final String PROCESS = "{d641c802-c557-4fb3-a7d2-574e090996ec}";
  private static final ObjectMapper JSON = new ObjectMapper();
  private final Instant first;

  AutonomousAccountRecords(Instant first) { this.first = first; }

  List<CanonicalTelemetryRecord> logins() {
    var rows = new ArrayList<CanonicalTelemetryRecord>();
    for (int i = 0; i < 5; i++) {
      rows.add(linux(10 * i, "auth.login.failure", "failure", Map.of("actor", "linqa", "program", "sshd")));
      rows.add(audit(10 * i, "auth.login.failure", 4625, "failure", Map.of(
          "TargetUserName", "winqa", "TargetDomainName", "QA", "SubjectLogonId", "0x3e7")));
    }
    rows.add(linux(60, "auth.login.success", "success", Map.of("actor", "linqa", "program", "sshd", "session_id", "451")));
    rows.add(windowsLogin(60, OLD_SESSION));
    // A successful login on the same source without preceding failures is an ordinary login.
    rows.add(linux(62, "auth.login.success", "success", Map.of("actor", "ordinary", "session_id", "452")));
    return rows;
  }

  List<CanonicalTelemetryRecord> linuxSudoAndUnconfirmedConnection() {
    return List.of(
        linux(90, "auth.privilege.sudo", "success", Map.of("actor", "root", "program", "sudo", "session_id", "451",
            "message", "linqa : TTY=pts/1 ; PWD=/tmp ; USER=root ; COMMAND=/usr/bin/id")),
        event(LINUX, 98, "process.network", Map.of("fields",
            networkFields(Map.of("User", "linqa", "session_id", "451")))));
  }

  List<CanonicalTelemetryRecord> linuxConnectionAndWindowsPrivilegeAssignment() {
    return List.of(
        network(LINUX, 115, Map.of("User", "linqa", "session_id", "451")),
        audit(70, "auth.privilege.assigned", 4672, "success", Map.of(
            "SubjectUserName", "winqa", "SubjectDomainName", "QA", "SubjectLogonId", OLD_SESSION)),
        network(WINDOWS, 80, Map.of("User", "QA\\winqa", "LogonId", OLD_SESSION)));
  }

  List<CanonicalTelemetryRecord> windowsGroupChangeWithOldSession() {
    return List.of(
        audit(90, "account.privilege.add", 4732, "success", Map.of(
            "SubjectUserName", "qaadmin", "SubjectDomainName", "QA", "SubjectLogonId", "0x9911",
            "MemberSid", SID, "TargetSid", "S-1-5-32-544")),
        network(WINDOWS, 110, Map.of("User", "QA\\winqa", "LogonId", OLD_SESSION)));
  }

  List<CanonicalTelemetryRecord> newWindowsSession() {
    // Sysmon network events carry ProcessGuid. A late process start will tie this one to the new logon.
    return List.of(windowsLogin(120, NEW_SESSION),
        network(WINDOWS, 150, Map.of("User", "QA\\winqa", "ProcessGuid", PROCESS)));
  }

  CanonicalTelemetryRecord lateWindowsProcess() {
    return event(WINDOWS, 130, "process.start", Map.of("event_id", 1, "fields", Map.of(
        "User", "QA\\winqa", "LogonId", NEW_SESSION, "ProcessGuid", PROCESS)));
  }

  private CanonicalTelemetryRecord windowsLogin(int seconds, String session) {
    return audit(seconds, "auth.login.success", 4624, "success", Map.of(
        "TargetUserName", "winqa", "TargetDomainName", "QA", "TargetUserSid", SID, "TargetLogonId", session));
  }

  private CanonicalTelemetryRecord linux(int seconds, String kind, String outcome, Map<String, ?> fields) {
    var payload = new LinkedHashMap<String, Object>(fields);
    payload.put("outcome", outcome);
    return event(LINUX, seconds, kind, payload);
  }

  private CanonicalTelemetryRecord audit(int seconds, String kind, int code, String outcome, Map<String, ?> fields) {
    return event(WINDOWS, seconds, kind, Map.of("event_id", code, "outcome", outcome,
        "channel", "Security", "provider", "Microsoft-Windows-Security-Auditing", "fields", fields));
  }

  private CanonicalTelemetryRecord network(String asset, int seconds, Map<String, ?> process) {
    var fields = networkFields(process);
    if (LINUX.equals(asset))
      return event(asset, seconds, "process.network", Map.of("connection_state", "ESTABLISHED", "fields", fields));
    return event(asset, seconds, "process.network", Map.of("event_id", 3, "provider", "Microsoft-Windows-Sysmon",
        "channel", "Microsoft-Windows-Sysmon/Operational", "fields", fields));
  }

  private static Map<String, Object> networkFields(Map<String, ?> process) {
    var fields = new LinkedHashMap<String, Object>(process);
    fields.putAll(Map.of("Initiated", "true", "Protocol", "TCP", "SourceIp", "10.7.1.8",
        "SourcePort", "50120", "DestinationIp", "93.184.216.34", "DestinationPort", "443"));
    return fields;
  }

  private CanonicalTelemetryRecord event(String asset, int seconds, String kind, Map<String, ?> fields) {
    Instant at = first.plusSeconds(seconds);
    var payload = new LinkedHashMap<String, Object>(fields);
    payload.put("dedup_key", asset + "-" + seconds + "-" + kind);
    payload.put("event_time", at.toString());
    payload.put("event_type", kind);
    payload.put("stored_at", Instant.now().toString());
    try {
      return CanonicalTelemetryRecord.event(at, asset, "AGENT", asset, kind, "INFO", JSON.writeValueAsString(payload));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }
}
