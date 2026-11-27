package org.castrelyx.manager.hunt.v2;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Item;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Match;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Called while publication holds the priority-state row lock and its database transaction. */
@Component
class SecurityIncidentPublication {
  private final JdbcTemplate db;

  SecurityIncidentPublication(JdbcTemplate db) {
    this.db = db;
  }

  void reconcile(Map<String, Match> openings, String caseId, List<Item> roots, Match incoming, Match combined) {
    if (roots.size() > 1) mergeIncidents(caseId, roots);

    // A later observation in this same scan may absorb this case or invalidate its attribution.
    // Defer new notifications until every finding in the scan has been reconciled.
    var sources = new ArrayList<Match>();
    for (Item root : roots) {
      Match pending = openings.remove(root.id());
      if (pending != null) sources.add(pending);
      sources.add(root.match());
    }
    if (!confirmedP1(combined)) return;
    if (periodic(combined)) {
      openings.put(caseId, combined);
      return;
    }
    // Another detector can be the representative of a merged case. Only an actual
    // P1 periodic detection on the confirmed asset qualifies for the opening page.
    sources.add(incoming);
    sources.stream().filter(SecurityIncidentPublication::periodic)
        .filter(m -> Objects.equals(combined.assetUid(), m.assetUid()))
        .max(Comparator.comparing(Match::lastSeenAt).thenComparingInt(Match::flowCount))
        .ifPresent(m -> openings.put(caseId, m));
  }

  private static boolean confirmedP1(Match match) {
    return "P1".equals(match.priority()) && "CONFIRMED".equals(match.attribution())
        && match.assetUid() != null && !match.assetUid().isBlank();
  }

  private static boolean periodic(Match match) {
    return confirmedP1(match) && "IP_PERIODIC".equals(match.detectionKind())
        && match.destinationIp() != null && !match.destinationIp().isBlank();
  }

  void openOrRefresh(String caseId, Match match, String snapshot, Instant at) {
    var existing = db.queryForList("select id from security_incidents where case_id=? and merged_into is null", String.class, caseId);
    Timestamp first = Timestamp.from(match.firstSeenAt()), last = Timestamp.from(match.lastSeenAt());
    if (!existing.isEmpty()) {
      db.update("""
          update security_incidents set title=?,asset_uid=?,asset_name=?,destination_ip=?,flow_count=?,
            first_seen_at=least(first_seen_at,?),last_seen_at=?,match_json=? where id=? and last_seen_at<=?
          """, match.title(), match.assetUid(), match.assetName(), match.destinationIp(), match.flowCount(),
          first, last, snapshot, existing.getFirst(), last);
      return;
    }
    String id = UUID.randomUUID().toString();
    Timestamp opened = Timestamp.from(at);
    db.update("""
        insert into security_incidents(id,case_id,title,asset_uid,asset_name,destination_ip,flow_count,
          first_seen_at,last_seen_at,opened_at,status,match_json) values(?,?,?,?,?,?,?,?,?,?,'OPEN',?)
        """, id, caseId, match.title(), match.assetUid(), match.assetName(), match.destinationIp(),
        match.flowCount(), first, last, opened, snapshot);
    db.update("""
        insert into security_incident_notifications(incident_id,status,attempts,next_attempt_at)
        values(?,'PENDING',0,?)
        """, id, opened);
  }

  private record Incident(String id, String caseId, String status, String acknowledgedBy, String resolvedBy) {
    int workOrder() {
      return switch (status) {
        case "OPEN" -> 0;
        case "ACKNOWLEDGED" -> 1;
        default -> 2;
      };
    }
  }

  private void mergeIncidents(String caseId, List<Item> roots) {
    String placeholders = String.join(",", Collections.nCopies(roots.size(), "?"));
    // Prefer the ID that already reached the on-call receiver, including a delivery
    // whose acknowledgement may have been lost. Never enqueue a new page for a merge.
    var incidents = db.query("""
        select i.id,i.case_id,i.status,i.acknowledged_by,i.resolved_by from security_incidents i
        join security_incident_notifications n on n.incident_id=i.id
        where i.merged_into is null and i.case_id in (%s)
        order by case when n.status in ('SENT','INBOX') then 0 when n.status='SENDING' then 1
          when n.status='RETRY' then 2 else 3 end,
          i.opened_at,i.id for update
        """.formatted(placeholders), (rs, n) -> new Incident(rs.getString("id"), rs.getString("case_id"),
            rs.getString("status"), rs.getString("acknowledged_by"), rs.getString("resolved_by")),
        roots.stream().map(Item::id).toArray());
    if (incidents.isEmpty()) return;
    Incident winner = incidents.getFirst();
    if (incidents.size() == 1 && winner.caseId().equals(caseId)) return;
    for (Incident other : incidents.subList(1, incidents.size())) {
      db.update("update security_incidents set merged_into=? where merged_into=?", winner.id(), other.id());
      db.update("update security_incidents set case_id=null,merged_into=? where id=?", winner.id(), other.id());
      db.update("""
          update security_incident_notifications set status='SUPERSEDED',lease_token=null,lease_until=null
          where incident_id=? and status in ('PENDING','RETRY','SENDING')
          """, other.id());
    }
    Incident work = incidents.stream().min(Comparator.comparingInt(Incident::workOrder)).orElseThrow();
    db.update("update security_incidents set case_id=?,status=?,acknowledged_by=?,resolved_by=? where id=?",
        caseId, work.status(), work.acknowledgedBy(), work.resolvedBy(), winner.id());
  }
}
