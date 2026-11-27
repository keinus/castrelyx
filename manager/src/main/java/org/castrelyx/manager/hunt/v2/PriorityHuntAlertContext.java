package org.castrelyx.manager.hunt.v2;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Adds operational context to network findings with a confirmed affected inventory asset. */
@Component
public class PriorityHuntAlertContext {
  private static final int EVIDENCE_LIMIT = 8;
  private static final int BATCH_SIZE = 64;
  private static final String TRUNCATED = "경보 근거는 사례별 최대 8건까지 표시됩니다.";
  // Group identical operational signals before applying the display limit.
  private static final String ALERTS_FOR_MATCH = """
      select * from (
        select %d as match_index, a.asset_uid, min(i.id) as alert_id, min(r.rule_type) as rule_type, i.origin_id,
               max(case upper(i.severity) when 'CRITICAL' then 3 when 'WARNING' then 2 else 1 end)
                 as severity_rank, min(i.first_seen_at) as first_seen_at, max(i.last_seen_at) as last_seen_at
        from assets a
        join alert_instances i on i.asset_id = a.id
        join alert_rules r on r.id = i.rule_id
        where a.asset_uid = ?
          and i.severity in ('INFO', 'WARNING', 'CRITICAL')
          and i.status <> 'MERGED'
          and r.rule_type <> 'hunt'
          and i.first_seen_at <= i.last_seen_at
          and i.first_seen_at <= ? and i.last_seen_at >= ?
        group by a.asset_uid, i.origin_id,
                 case when i.origin_id is null then r.rule_type end,
                 case when i.origin_id is null then i.first_seen_at end,
                 case when i.origin_id is null then i.last_seen_at end,
                 case when i.origin_id is null then i.state_key end,
                 case when i.origin_id is null and (i.state_key is null or i.state_key = '') then i.id else 0 end
        order by severity_rank desc, last_seen_at desc, alert_id asc
        limit %d
      ) matching_alerts
      """;

  private final JdbcTemplate db;

  public PriorityHuntAlertContext(JdbcTemplate db) {
    this.db = db;
  }

  public List<PriorityHunt.Match> enrich(List<PriorityHunt.Match> matches) {
    var scopes = new ArrayList<Integer>();
    for (int index = 0; index < matches.size(); index++) {
      var match = matches.get(index);
      if ("CONFIRMED".equals(match.attribution()) && match.assetUid() != null && !match.assetUid().isBlank()
          && match.firstSeenAt() != null && match.lastSeenAt() != null
          && !match.firstSeenAt().isAfter(match.lastSeenAt())) {
        scopes.add(index);
      }
    }
    if (scopes.isEmpty()) return matches;

    var enriched = new ArrayList<>(matches);
    for (int offset = 0; offset < scopes.size(); offset += BATCH_SIZE) {
      var batch = scopes.subList(offset, Math.min(offset + BATCH_SIZE, scopes.size()));
      var alertsByMatch = loadAlerts(matches, batch);
      alertsByMatch.forEach((index, alerts) -> enriched.set(index, append(matches.get(index), alerts)));
    }
    return List.copyOf(enriched);
  }

  private Map<Integer, List<Alert>> loadAlerts(List<PriorityHunt.Match> matches, List<Integer> batch) {
    var queries = new ArrayList<String>(batch.size());
    var parameters = new ArrayList<Object>(batch.size() * 3);
    for (int index : batch) {
      var match = matches.get(index);
      queries.add(ALERTS_FOR_MATCH.formatted(index, EVIDENCE_LIMIT + 1));
      parameters.add(match.assetUid());
      parameters.add(Timestamp.from(match.lastSeenAt()));
      parameters.add(Timestamp.from(match.firstSeenAt()));
    }

    var alertsByMatch = new HashMap<Integer, List<Alert>>();
    String sql = String.join(" union all ", queries)
        + " order by match_index, severity_rank desc, last_seen_at desc, alert_id asc";
    db.query(sql, row -> {
      int index = row.getInt("match_index");
      // Some databases compare asset_uid case-insensitively. Exact identity is required here.
      if (matches.get(index).assetUid().equals(row.getString("asset_uid"))) {
        var alert = new Alert(row.getLong("alert_id"), row.getString("rule_type"), row.getString("origin_id"),
            row.getInt("severity_rank"), row.getTimestamp("first_seen_at").toInstant(),
            row.getTimestamp("last_seen_at").toInstant());
        alertsByMatch.computeIfAbsent(index, ignored -> new ArrayList<>()).add(alert);
      }
    }, parameters.toArray());
    return alertsByMatch;
  }

  private static PriorityHunt.Match append(PriorityHunt.Match match, List<Alert> alerts) {
    var evidence = new ArrayList<>(match.evidence());
    var ids = new HashSet<String>();
    evidence.forEach(item -> ids.add(item.id()));
    for (var alert : alerts.subList(0, Math.min(alerts.size(), EVIDENCE_LIMIT))) {
      String id = "alert:" + alert.id();
      if (ids.add(id)) {
        Instant observed = alert.lastSeen().isAfter(match.lastSeenAt()) ? alert.firstSeen() : alert.lastSeen();
        evidence.add(new PriorityHunt.Evidence(id, "MANAGER_ALERT", "OPERATIONAL_ALERT", observed,
            severity(alert.severityRank()) + " · " + category(alert.ruleType()),
            alert.originId() == null ? "CONTEXT" : "DERIVED", alert.originId()));
      }
    }

    var gaps = new ArrayList<>(match.gaps());
    if (alerts.size() > EVIDENCE_LIMIT && !gaps.contains(TRUNCATED)) gaps.add(TRUNCATED);
    return new PriorityHunt.Match(match.groupKey(), match.title(), match.assetUid(), match.assetName(),
        match.sourceIp(), match.destinationIp(), match.observer(), match.priority(), match.confidence(),
        match.firstSeenAt(), match.lastSeenAt(), match.flowCount(), match.reasons(), List.copyOf(gaps),
        List.copyOf(evidence), match.flowIds(), match.detectionKind(), match.subjectType(), match.subject(),
        match.attribution(), match.candidateAssets());
  }

  private static String severity(int rank) {
    return switch (rank) {
      case 3 -> "CRITICAL";
      case 2 -> "WARNING";
      default -> "INFO";
    };
  }

  private static String category(String ruleType) {
    return switch (ruleType) {
      case "agent_heartbeat_stale" -> "에이전트 연결 지연";
      case "cpu_threshold" -> "CPU 사용량 초과";
      case "memory_threshold" -> "메모리 사용량 초과";
      case "disk_threshold" -> "디스크 사용량 초과";
      case "interface_down" -> "인터페이스 중단";
      case "interface_error_spike" -> "인터페이스 오류 급증";
      case "snmp_poll_failure" -> "SNMP 폴링 실패";
      case "logparser_output_failure" -> "로그 출력 실패";
      default -> "운영 경보";
    };
  }

  private record Alert(long id, String ruleType, String originId, int severityRank, Instant firstSeen, Instant lastSeen) {}
}
