package org.castrelyx.manager.hunt.v2;

import static org.castrelyx.manager.hunt.v2.PriorityHunt.*;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.castrelyx.manager.auth.AuthUser;
import org.castrelyx.manager.auth.Role;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class HuntOverview {
  private static final int LIST_LIMIT = 100;
  private static final String JOIN = """
       from hunt_priority_cases c left join hunt_priority_followups f on f.case_id=c.id
      """;
  private static final String RECENT = """
       where c.merged_into is null and c.last_seen_at>=? and c.last_seen_at<=?
       and (c.changed_at between ? and ? or c.last_seen_at between ? and ? or f.evidence_at between ? and ?
      """;
  private static final String RECENCY = "greatest(c.last_seen_at,coalesce(c.changed_at,c.last_seen_at),coalesce(f.evidence_at,c.last_seen_at)";
  private static final String CANDIDATES = ") and c.priority in ('P1','P2')";
  private static final String ACTIVITY = " or f.decision_at between ? and ?) and c.priority='P3'";
  private final JdbcTemplate db;
  private final PriorityHuntStore store;
  private final HuntFollowUps followUps;
  private final Clock clock;

  HuntOverview(JdbcTemplate db, PriorityHuntStore store, HuntFollowUps followUps, Clock clock) {
    this.db = db;
    this.store = store;
    this.followUps = followUps;
    this.clock = clock;
  }

  public record Entry(String id, Match match, List<String> relatedCaseIds, String changeReason, Instant changedAt,
      String incidentId, HuntFollowUps.Decision followUp, List<HuntFollowUps.Decision> followUpHistory) {}
  public record View(String status, String message, Instant lastAttemptAt, Instant lastSuccessAt, List<Coverage> coverage,
      Instant windowFrom, Instant windowUntil, long openP1, long recentCount, long activityCount, List<Entry> cases, List<Entry> activities) {}
  private record Row(String id, Match match, String reason, Instant changedAt, String incidentId) {}

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public View read(AuthUser actor) {
    Instant until = clock.instant(), from = until.minus(Duration.ofDays(1));
    Timestamp end = Timestamp.from(until), start = Timestamp.from(from);
    var range = List.<Object>of(Timestamp.from(until.minus(Duration.ofDays(30))), end, start, end, start, end, start, end);
    var activityRange = new ArrayList<>(range);
    activityRange.add(start);
    activityRange.add(end);
    var latest = store.latestScan();
    long open = db.queryForObject("""
        select count(*) from security_incidents
        where merged_into is null and status in ('OPEN','ACKNOWLEDGED') and current_priority='P1'
        """, Long.class);
    long recent = db.queryForObject("select count(*)" + JOIN + RECENT + CANDIDATES, Long.class, range.toArray());
    long activityCount = db.queryForObject("select count(*)" + JOIN + RECENT + ACTIVITY, Long.class, activityRange.toArray());
    var candidates = rows(CANDIDATES, RECENCY + ")", range);
    var activities = rows(ACTIVITY, RECENCY + ",coalesce(f.decision_at,c.last_seen_at))", activityRange);
    var visible = new ArrayList<>(candidates);
    visible.addAll(activities);
    var history = followUps.history(visible.stream().map(Row::id).toList());
    return new View(latest.status(), latest.message(), latest.lastAttemptAt(), latest.lastSuccessAt(), latest.coverage(),
        from, until, open, recent, activityCount, entries(candidates, visible, history, actor), entries(activities, visible, history, actor));
  }

  private List<Row> rows(String filter, String ordering, List<Object> params) {
    return db.query("select c.id,c.match_json,c.change_reason,c.changed_at,i.id as incident_id," + ordering
        + " as activity_at" + JOIN + "left join security_incidents i on i.case_id=c.id and i.merged_into is null "
        + RECENT + filter + " order by c.priority,activity_at desc,c.last_seen_at desc,c.id limit " + LIST_LIMIT,
        (rs, n) -> {
          Timestamp changed = rs.getTimestamp("changed_at");
          return new Row(rs.getString("id"), followUps.readMatch(rs.getString("match_json")), rs.getString("change_reason"),
              changed == null ? null : changed.toInstant(), rs.getString("incident_id"));
        }, params.toArray());
  }

  private static List<Entry> entries(List<Row> rows, List<Row> visible, Map<String,List<HuntFollowUps.Decision>> history,
      AuthUser actor) {
    return rows.stream().map(row -> {
      var linked = visible.stream().filter(other -> !row.id().equals(other.id())
          && PriorityHuntStore.related(row.match(), other.match())).limit(8).map(Row::id).toList();
      var decisions = history.getOrDefault(row.id(), List.of()).stream().map(d -> display(d, actor)).toList();
      return new Entry(row.id(), HuntRedaction.priorityMatch(row.match(), actor), linked, row.reason(), row.changedAt(),
          row.incidentId(), decisions.isEmpty() ? null : decisions.getFirst(), decisions);
    }).toList();
  }

  private static HuntFollowUps.Decision display(HuntFollowUps.Decision d, AuthUser actor) {
    if (actor.role() == Role.ADMIN) return d;
    return new HuntFollowUps.Decision(d.version(), d.status(), d.actor(), d.checkedAt(), d.windowFrom(), d.windowEnd(),
        d.detector(), d.source(), d.assetUid(), d.priority(), d.coverageStatus(), d.coverageFrom(), d.coverageUntil(),
        HuntRedaction.mask(d.message()), d.evidence(), d.gaps().stream().map(HuntRedaction::mask).toList());
  }
}
