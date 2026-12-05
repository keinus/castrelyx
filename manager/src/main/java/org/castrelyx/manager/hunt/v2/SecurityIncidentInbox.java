package org.castrelyx.manager.hunt.v2;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import org.castrelyx.manager.auth.AuthUser;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class SecurityIncidentInbox {
  public enum Status { OPEN, ACKNOWLEDGED, RESOLVED }

  public record Summary(String id, String caseId, String title, String priority, String status,
      String assetUid, String assetName, String destinationIp, Integer flowCount, Instant firstSeenAt,
      Instant lastSeenAt, Instant openedAt, String acknowledgedBy, String resolvedBy,
      String notificationStatus, Instant notifiedAt, int notificationAttempts, String detectionKind,
      String subjectType, String subject, int evidenceCount, String attribution, String initialPriority,
      String initialAssetUid, int assessmentVersion, Instant assessedAt) {}
  public record Assessment(int version, String priority, String attribution, String assetUid, Instant at, String reason) {}
  public record Detail(@JsonUnwrapped Summary summary, PriorityHunt.Match match, List<Assessment> assessments) {
    public Detail forUser(AuthUser user) {
      return new Detail(summary, HuntRedaction.priorityMatch(match, user), assessments);
    }
  }
  public record InboxNotification(String incidentId, String title, Instant receivedAt) {}
  public record Page(List<Summary> items, long total, long openCount, boolean notificationConfigured,
      String notificationChannel, InboxNotification latestInboxNotification) {}

  private static final String FIELDS = """
      i.id,i.case_id,i.title,i.status,i.asset_uid,i.asset_name,i.destination_ip,i.flow_count,
      i.first_seen_at,i.last_seen_at,i.opened_at,i.acknowledged_by,i.resolved_by,
      i.detection_kind,i.subject_type,coalesce(i.subject_value,i.destination_ip) as subject_value,
      coalesce(i.evidence_count,i.flow_count,0) as evidence_count,i.attribution,
      i.current_priority,i.initial_priority,coalesce(i.initial_asset_uid,i.asset_uid) as initial_asset_uid,
      i.assessment_version,coalesce(i.assessed_at,i.opened_at) as assessed_at,n.status as notification_status,n.sent_at,n.attempts
      """;
  private static final String DELIVERY = " join security_incident_notifications n on n.incident_id=i.id ";
  private static final String CANONICAL = """
      from security_incidents link join security_incidents i on i.id=coalesce(link.merged_into,link.id)
      """;
  private final JdbcTemplate db;
  private final ObjectMapper json;
  private final IncidentNotificationDispatcher notifications;

  public SecurityIncidentInbox(JdbcTemplate db, ObjectMapper json, IncidentNotificationDispatcher notifications) {
    this.db = db;
    this.json = json;
    this.notifications = notifications;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Page list(Status status, int limit, int offset) {
    if (limit < 1 || limit > 100 || offset < 0)
      throw new IllegalArgumentException("조회 건수는 1~100, 시작 위치는 0 이상이어야 합니다.");
    String filter = status == null ? null : status.name();
    record Counts(long total, long open) {}
    Counts counts = db.queryForObject("""
        select count(case when ? is null or status=? then 1 end) as total,
               count(case when status='OPEN' and current_priority='P1' then 1 end) as open_count
        from security_incidents where merged_into is null
        """, (row, index) -> new Counts(row.getLong("total"), row.getLong("open_count")), filter, filter);
    String statusClause = filter == null
        ? " order by case i.status when 'OPEN' then 0 when 'ACKNOWLEDGED' then 1 else 2 end, "
        : " and i.status=? order by ";
    String query = "select " + FIELDS + " from security_incidents i " + DELIVERY
        + " where i.merged_into is null" + statusClause
        + "i.last_seen_at desc,i.opened_at desc,i.id limit ? offset ?";
    Object[] params = filter == null ? new Object[]{limit, offset} : new Object[]{filter, limit, offset};
    var items = db.query(query, (row, index) -> summary(row), params);
    var latest = db.query("""
        select i.id,i.title,n.sent_at from security_incidents i
        join security_incident_notifications n on n.incident_id=i.id
        where i.merged_into is null and i.status='OPEN' and i.current_priority='P1'
          and n.status='INBOX' and n.sent_at is not null
        order by n.sent_at desc,i.id desc limit 1
        """, (row, index) -> new InboxNotification(row.getString("id"), PriorityHunt.alertTitle(row.getString("title")),
            row.getTimestamp("sent_at").toInstant())).stream().findFirst().orElse(null);
    return new Page(items, counts.total(), counts.open(), notifications.configured(), notifications.channel(), latest);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Detail detail(String id) {
    record Snapshot(Summary summary, PriorityHunt.Match match) {}
    var incident = db.query("select " + FIELDS + ",i.match_json " + CANONICAL + DELIVERY + " where link.id=?",
        (row, index) -> new Snapshot(summary(row), match(row.getString("match_json"))), id)
        .stream().findFirst().orElseThrow(SecurityIncidentInbox::missing);
    var history = db.query("""
        select version,priority,attribution,asset_uid,assessed_at,reason from security_incident_assessments
        where incident_id=? order by version
        """, (r,n) -> new Assessment(r.getInt(1),r.getString(2),r.getString(3),r.getString(4),
            r.getTimestamp(5).toInstant(),r.getString(6)), incident.summary().id());
    return new Detail(incident.summary(), incident.match(), history);
  }

  @Transactional
  public Detail transition(String id, Status next, String actor) {
    // Publication uses the same lock while folding incident aliases and preserving decisions.
    db.queryForObject("select id from hunt_priority_state where id=1 for update", Integer.class);
    String root = db.query("select coalesce(merged_into,id) from security_incidents where id=?",
        (row, index) -> row.getString(1), id).stream().findFirst().orElseThrow(SecurityIncidentInbox::missing);
    switch (next) {
      case ACKNOWLEDGED -> db.update("""
          update security_incidents set status='ACKNOWLEDGED',acknowledged_by=?
          where id=? and status='OPEN'
          """, actor, root);
      case RESOLVED -> db.update("""
          update security_incidents set status='RESOLVED',resolved_by=?
          where id=? and status in ('OPEN','ACKNOWLEDGED')
          """, actor, root);
      default -> throw new IllegalArgumentException("지원하지 않는 인시던트 상태 변경입니다.");
    }
    return detail(root);
  }

  private static Summary summary(ResultSet row) throws SQLException {
    var sent = row.getTimestamp("sent_at");
    return new Summary(row.getString("id"), row.getString("case_id"), PriorityHunt.alertTitle(row.getString("title")), row.getString("current_priority"),
        row.getString("status"), row.getString("asset_uid"), row.getString("asset_name"),
        row.getString("destination_ip"), row.getObject("flow_count", Integer.class), row.getTimestamp("first_seen_at").toInstant(),
        row.getTimestamp("last_seen_at").toInstant(), row.getTimestamp("opened_at").toInstant(),
        row.getString("acknowledged_by"), row.getString("resolved_by"), row.getString("notification_status"),
        sent == null ? null : sent.toInstant(), row.getInt("attempts"), row.getString("detection_kind"),
        row.getString("subject_type"), row.getString("subject_value"), row.getInt("evidence_count"),
        row.getString("attribution"), row.getString("initial_priority"), row.getString("initial_asset_uid"),
        row.getInt("assessment_version"), row.getTimestamp("assessed_at").toInstant());
  }

  private PriorityHunt.Match match(String snapshot) {
    // The detector's typed projection contains representative summaries and excludes raw events and flow IDs.
    try {
      return json.readValue(snapshot, PriorityHunt.Match.class);
    } catch (JsonProcessingException invalid) {
      throw new IllegalStateException("인시던트의 탐지 근거를 읽을 수 없습니다.");
    }
  }

  private static ResponseStatusException missing() {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "인시던트를 찾을 수 없습니다.");
  }
}
