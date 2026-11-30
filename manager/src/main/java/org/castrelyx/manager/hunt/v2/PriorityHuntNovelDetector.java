package org.castrelyx.manager.hunt.v2;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.castrelyx.manager.hunt.v2.PriorityHunt.*;
import org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.Group;
import org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.Observation;
import static org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.*;

/** The reader supplies previously unseen destinations with sufficient source-specific history. */
final class PriorityHuntNovelDetector {
  static final String KIND = "NEW_DESTINATION_PERIODIC";
  static final String BASELINE = "history.baseline";
  private static final Set<String> WARNING_TYPES = Set.of("zeek.notice", "zeek.weird");
  private static final Comparator<Observation> WIRE_ORDER = Comparator.comparing(Observation::at)
      .thenComparing(e -> value(e.row(), "notice_id").isEmpty())
      .thenComparing(Observation::sensor).thenComparing(Observation::id);

  private PriorityHuntNovelDetector() {}

  static List<Match> correlate(List<Map<String,Object>> rows, List<Indicator> active, Instant asOf) {
    var known = new HashSet<String>();
    for (Indicator ioc : active) {
      if (!"ip".equals(ioc.type())) continue;
      var ip = address(ioc.value());
      if (ip != null) known.add(ip.getHostAddress());
    }
    var wires = new ArrayList<Observation>();
    for (var row : rows) {
      if (!"SECURITY_ROUTER".equals(row.get("source_type")) || !"zeek.conn".equals(row.get("event_type"))) continue;
      var dst = address(value(row, "dst_ip"));
      if (dst == null || !external(dst) || known.contains(dst.getHostAddress())) continue;
      var flow = observation(row, dst, asOf, true);
      if (flow != null) wires.add(flow);
    }
    var groups = new LinkedHashMap<Group,List<Observation>>();
    for (var wire : uniqueRouters(wires, WIRE_ORDER))
      groups.computeIfAbsent(wire.group(), unused -> new ArrayList<>()).add(wire);

    var result = new ArrayList<Match>();
    for (var entry : groups.entrySet()) {
      for (var episode : episodes(entry.getValue())) {
        Observation warned = null;
        Evidence receipt = null;
        for (Observation parent : episode) {
          Evidence warning = warning(parent, asOf);
          if (warning != null) {
            warned = parent;
            receipt = warning;
            break;
          }
        }
        result.add(match(entry.getKey(), episode, warned, receipt));
      }
    }
    return List.copyOf(result);
  }

  private static Evidence warning(Observation parent, Instant asOf) {
    var row = parent.row();
    String kind = value(row, "notice_kind"), id = value(row, "notice_id");
    Instant at = instant(value(row, "notice_at"));
    String uid = value(row, "connection_uid");
    if (id.isEmpty() || uid.isEmpty() || !WARNING_TYPES.contains(kind)
        || at == null || at.isAfter(asOf) || Duration.between(parent.at(), at).abs().compareTo(Duration.ofMinutes(30)) > 0)
      return null;
    String name = value(row, "notice_name");
    if (PriorityHuntRouterNotices.sensorNotice(name)) return null;
    String summary = "Router 경고 · Zeek 연결 UID " + uid;
    if (!name.isEmpty() && name.length() <= 160) summary += " · " + name;
    return new Evidence(id, parent.sensor(), kind, at, summary, "DERIVED", eventOrigin(parent.sensor(), parent.id(), parent.at()));
  }

  private static Match match(Group group, List<Observation> episode, Observation parent, Evidence warning) {
    var first = episode.getFirst();
    var last = episode.getLast();
    var evidence = new LinkedHashSet<Evidence>();
    evidence.add(wireEvidence(first));
    if (warning != null) {
      evidence.add(wireEvidence(parent));
      evidence.add(warning);
    }
    evidence.add(wireEvidence(last));
    String key = HuntWorkspace.hash(KIND + "/" + group.digest());
    var baseline = instant(value(first.row(), "baseline_until"));
    if (baseline != null) {
      // Key and timestamp identify the episode. Repeated overlapping scans retain its original lookup bounds.
      evidence.add(new Evidence(HuntWorkspace.hash(BASELINE + "/" + key + "/" + first.at()), group.observer(),
          BASELINE, first.at(), "같은 Router·출발지의 이력 조회 " + baseline.minus(Duration.ofDays(7)) + " ~ " + baseline,
          "CONTEXT", "zeek.history:" + baseline));
    }
    var reasons = new ArrayList<>(List.of("분석 구간 전 7일 동안 같은 Router와 출발지에서 3개 이상의 날짜에 통신을 관측했고 이 목적지로 성립한 연결은 없었습니다.",
        "30분 내 같은 외부 목적지와 서비스로 20회 이상 주기적으로 통신했습니다. 간격 중앙값 10~300초, 변동계수 0.2 이하입니다."));
    var gaps = new ArrayList<String>();
    if (warning != null) reasons.add("반복 통신 중 한 연결의 UID가 같은 센서의 Router 경고와 일치했습니다.");
    else gaps.add("같은 연결에서 발생한 보안 경고를 확인하지 못했습니다.");
    gaps.add("발신 자산과 프로세스는 추가 확인이 필요합니다.");
    return new Match(key, warning == null ? "처음 관측한 목적지로 주기적 통신" : "처음 관측한 목적지로 주기적 통신 및 Router 경고",
        null, null, group.src(), group.dst(), group.observer(), warning == null ? "P3" : "P2",
        warning == null ? "LOW" : "MEDIUM", first.at(), last.at(), episode.size(), reasons, gaps, List.copyOf(evidence),
        episode.stream().map(Observation::flowId).toList(), KIND, "ip", group.dst(), "UNKNOWN", List.of());
  }
}
