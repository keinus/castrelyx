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

    // Publish only the final attribution for an episode at the end of this scan's transaction.
    var sources = new ArrayList<Match>();
    for (Item root : roots) {
      Match pending = openings.remove(root.id());
      if (pending != null) sources.add(pending);
      sources.add(root.match());
    }
    if ("AMBIGUOUS".equals(combined.attribution()) || eligible(combined)) {
      openings.put(caseId, combined);
      return;
    }
    if (!confirmedP1(combined)) return;
    // A related detector can represent a case without qualifying for publication itself.
    sources.add(incoming);
    sources.stream().filter(SecurityIncidentPublication::eligible)
        .filter(m -> Objects.equals(combined.assetUid(), m.assetUid()))
        .max(Comparator.comparing(Match::lastSeenAt).thenComparingInt(Match::flowCount))
        .ifPresent(m -> openings.put(caseId, m));
  }

  private static boolean confirmedP1(Match match) {
    return "P1".equals(match.priority()) && "CONFIRMED".equals(match.attribution())
        && match.assetUid() != null && !match.assetUid().isBlank();
  }

  private static boolean eligible(Match match) {
    return confirmedP1(match) && ("IP_PERIODIC".equals(match.detectionKind())
        && match.destinationIp() != null && !match.destinationIp().isBlank()
        || PriorityHuntAccountDetector.verifiedP1(match));
  }

  private record Decision(String id, int version, String priority, String attribution, String asset,
                          Instant assessedAt, Instant lastSeenAt) {}

  void openOrRefresh(String caseId, Match match, String snapshot, Instant at) {
    var existing = db.query("""
        select id,assessment_version,current_priority,attribution,asset_uid,coalesce(assessed_at,opened_at),last_seen_at
        from security_incidents where case_id=? and merged_into is null for update
        """, (r,n) -> new Decision(r.getString(1), r.getInt(2), r.getString(3), r.getString(4),
            r.getString(5), r.getTimestamp(6).toInstant(), r.getTimestamp(7).toInstant()), caseId);
    boolean disputed = "AMBIGUOUS".equals(match.attribution());
    boolean network = "IP_PERIODIC".equals(match.detectionKind());
    Timestamp first = Timestamp.from(match.firstSeenAt()), last = Timestamp.from(match.lastSeenAt());
    if (existing.isEmpty()) {
      if (!eligible(match)) return;
      String id = UUID.randomUUID().toString();
      Timestamp opened = Timestamp.from(at);
      db.update("""
          insert into security_incidents(id,case_id,title,asset_uid,asset_name,destination_ip,flow_count,
            first_seen_at,last_seen_at,opened_at,match_json,detection_kind,subject_type,subject_value,
            evidence_count,initial_asset_uid,assessed_at) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
          """, id, caseId, match.title(), match.assetUid(), match.assetName(), network ? match.destinationIp() : null,
          network ? match.flowCount() : null, first, last, opened, snapshot, match.detectionKind(), match.subjectType(),
          match.subject(), evidenceCount(match), match.assetUid(), opened);
      initialAssessment(id);
      db.update("insert into security_incident_notifications(incident_id,next_attempt_at) values(?,?)", id, opened);
      return;
    }
    if (!disputed && !eligible(match)) return;
    Decision decision = existing.getFirst();
    String priority = disputed ? "P2" : "P1";
    String asset = disputed ? null : match.assetUid();
    boolean changed = !priority.equals(decision.priority()) || !match.attribution().equals(decision.attribution())
        || !Objects.equals(asset, decision.asset());
    if (!changed && match.lastSeenAt().isBefore(decision.lastSeenAt())) return;
    int version = decision.version() + (changed ? 1 : 0);
    Instant assessed = changed && at.isAfter(decision.assessedAt()) ? at : decision.assessedAt();
    if (changed && decision.version() == 1) initialAssessment(decision.id());
    db.update("""
        update security_incidents set initial_asset_uid=coalesce(initial_asset_uid,asset_uid),
          title=?,asset_uid=?,asset_name=?,first_seen_at=least(first_seen_at,?),last_seen_at=greatest(last_seen_at,?),
          match_json=?,current_priority=?,attribution=?,assessment_version=?,assessed_at=?,evidence_count=? where id=?
        """, match.title(), asset, disputed ? null : match.assetName(), first, last, snapshot,
        priority, match.attribution(), version, Timestamp.from(assessed), evidenceCount(match), decision.id());
    if (!disputed) db.update("""
        update security_incidents set detection_kind=?,subject_type=?,subject_value=?,destination_ip=?,flow_count=? where id=?
        """, match.detectionKind(), match.subjectType(), match.subject(), network ? match.destinationIp() : null,
        network ? match.flowCount() : null, decision.id());
    if (!changed) return;
    db.update("""
        insert into security_incident_assessments(incident_id,version,priority,attribution,asset_uid,assessed_at,reason,match_json)
        values(?,?,?,?,?,?,?,?)
        """, decision.id(), version, priority, match.attribution(), asset, Timestamp.from(assessed),
        disputed ? "자산 귀속 재검토" : "영향 자산 재확인", snapshot);
    IncidentNotificationDispatcher.reassess(db, decision.id(), !disputed, version, Timestamp.from(assessed));
  }

  private static int evidenceCount(Match match) {
    record Origin(String source, String id) {}
    return Math.toIntExact(match.evidence().stream().filter(item -> "DIRECT".equals(item.relation()))
        .map(item -> new Origin(item.source(), item.originId())).distinct().count());
  }

  private void initialAssessment(String id) {
    db.update("""
        insert into security_incident_assessments(incident_id,version,priority,attribution,asset_uid,assessed_at,reason,match_json)
        select id,1,initial_priority,attribution,asset_uid,opened_at,'최초 P1 판정',match_json
        from security_incidents where id=? and not exists (
          select 1 from security_incident_assessments where incident_id=? and version=1)
        """, id, id);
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
        order by case when n.status in ('SENT','INBOX') then 0 when n.status in ('SENDING','UNCERTAIN') then 1
          when n.status='RETRY' or n.attempts>0 then 2 else 3 end,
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
          update security_incident_notifications set status=case when send_started_at is not null and status='SENDING'
            then 'UNCERTAIN' else 'SUPERSEDED' end,lease_token=null,lease_until=null
          where incident_id=? and status in ('PENDING','RETRY','SENDING','HELD')
          """, other.id());
    }
    Incident work = incidents.stream().min(Comparator.comparingInt(Incident::workOrder)).orElseThrow();
    db.update("update security_incidents set case_id=?,status=?,acknowledged_by=?,resolved_by=? where id=?",
        caseId, work.status(), work.acknowledgedBy(), work.resolvedBy(), winner.id());
  }
}
