package org.castrelyx.manager.hunt.v2;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Short transactions fence the worker. ClickHouse and feed reads take place outside the lock. */
@Component
final class PriorityHuntRanges {
  static final Duration HISTORY = Duration.ofDays(30);
  static final int NORMAL_STEP = 6 * 3600;
  static final int MIN_STEP = 5 * 60;
  private final JdbcTemplate db;
  private final TransactionTemplate transactions;
  private final TransactionTemplate snapshot;

  // A second bounded interval preserves incoming work while the current cursor advances.
  record Span(Instant from, Instant until) {
    static Span of(Instant from, Instant until) {
      return from == null || until == null || !from.isBefore(until) ? null : new Span(from, until);
    }
    static Span union(Span a, Span b) {
      if (a == null) return b;
      if (b == null) return a;
      return new Span(a.from.isBefore(b.from) ? a.from : b.from, a.until.isAfter(b.until) ? a.until : b.until);
    }
    boolean contains(Span other) {
      return other == null || (!other.from.isBefore(from) && !other.until.isAfter(until));
    }
  }
  record Window(String id, Instant attempt, Instant liveUntil, Instant before, Instant floor,
                Instant finished, int seconds, boolean incomplete, boolean covered, Span pending, Instant fullScheduledAt) {
    static Window fresh(String id) {
      return new Window(id, Instant.EPOCH, null, null, null, null, NORMAL_STEP, false, false, null, null);
    }
  }

  PriorityHuntRanges(JdbcTemplate db, PlatformTransactionManager manager) {
    this.db = db;
    this.transactions = new TransactionTemplate(manager);
    this.snapshot = new TransactionTemplate(manager);
    snapshot.setReadOnly(true);
    snapshot.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  <T> T snapshot(Supplier<T> read) { return snapshot.execute(tx -> read.get()); }

  String claim(Instant now) {
    String token = UUID.randomUUID().toString();
    int acquired = db.update("update hunt_priority_worker set lease_id=?,lease_until=? where id=1"
        + " and (lease_id is null or lease_until<=?)", token, ts(now.plusSeconds(600)), ts(now));
    return acquired == 1 ? token : null;
  }

  void finish(String token, Runnable publish) {
    transactions.executeWithoutResult(tx -> {
      String owner = db.queryForObject("select lease_id from hunt_priority_worker where id=1 for update", String.class);
      if (!token.equals(owner)) return;
      publish.run();
      db.update("update hunt_priority_worker set lease_id=null,lease_until=null where id=1");
    });
  }

  Map<String, Window> windows() {
    Map<String, Window> windows = new HashMap<>();
    db.query("select * from hunt_priority_windows", (ResultSet rs) -> {
      String id = rs.getString("scope_id");
      windows.put(id, new Window(id, instant(rs,"last_attempt_at"), instant(rs,"live_until"),
          instant(rs,"replay_before"), instant(rs,"replay_floor"), instant(rs,"replay_finished_at"),
          rs.getInt("replay_seconds"), rs.getBoolean("replay_incomplete"), rs.getBoolean("coverage_complete"),
          Span.of(instant(rs,"pending_from"), instant(rs,"pending_until")), instant(rs,"full_scheduled_at")));
    });
    return windows;
  }

  void save(Window w) {
    db.update("""
        insert into hunt_priority_windows(scope_id,last_attempt_at,live_until,replay_before,
          replay_floor,replay_finished_at,replay_seconds,replay_incomplete,coverage_complete,pending_from,pending_until,full_scheduled_at)
        values (?,?,?,?,?,?,?,?,?,?,?,?) on duplicate key update last_attempt_at=values(last_attempt_at),
          live_until=values(live_until),replay_before=values(replay_before),replay_floor=values(replay_floor),
          replay_finished_at=values(replay_finished_at),replay_seconds=values(replay_seconds),
          replay_incomplete=values(replay_incomplete),coverage_complete=values(coverage_complete),
          pending_from=values(pending_from),pending_until=values(pending_until),full_scheduled_at=values(full_scheduled_at)
        """, w.id(),ts(w.attempt()),ts(w.liveUntil()),ts(w.before()),ts(w.floor()),ts(w.finished()),
        w.seconds(),w.incomplete(),w.covered(),w.pending() == null ? null : ts(w.pending().from()),
        w.pending() == null ? null : ts(w.pending().until()),ts(w.fullScheduledAt()));
    db.update("delete from hunt_priority_windows where last_attempt_at<?",ts(w.attempt().minus(HISTORY)));
  }

  record Sources(List<PriorityHunt.Binding> agents, Map<String, Instant> registered, Map<String,String> assets) {
    int missing(PriorityHunt.Telemetry observations, Instant from, Instant until, boolean agentsOnly) {
      int missing = 0;
      for (var source : registered.entrySet()) {
        if (agentsOnly && !source.getKey().startsWith("AGENT:")) continue;
        Instant since = source.getValue();
        if (!since.isBefore(until)) continue;
        Instant last = observations.sourceLastSeen().get(source.getKey());
        if (last == null || last.isBefore(from) || last.isBefore(since)) missing++;
      }
      return missing;
    }
  }

  Sources sources() {
    List<PriorityHunt.Binding> agents = new ArrayList<>();
    Map<String, Instant> registered = new HashMap<>();
    Map<String, Set<String>> owners = new HashMap<>();
    Set<String> conflicts = new HashSet<>();
    db.query("""
        select b.source_type, b.source_id, a.asset_uid, min(b.attributed_since) as bound_at,
               coalesce(o.conflicted,false) as conflicted
        from asset_source_bindings b join assets a on a.id = b.asset_id
        left join agent_binding_observations o on b.source_type='AGENT' and o.source_id=b.source_id
        where b.source_type in ('SECURITY_ROUTER','AGENT') group by b.source_type,b.source_id,a.asset_uid,o.conflicted
        """, (ResultSet row) -> {
      String type = row.getString("source_type"), id = row.getString("source_id");
      Instant since = instant(row, "bound_at");
      String key = type + ":" + id;
      registered.merge(key, since, (a, b) -> a.isBefore(b) ? a : b);
      owners.computeIfAbsent(key, unused -> new HashSet<>()).add(row.getString("asset_uid"));
      if (row.getBoolean("conflicted")) conflicts.add(key);
      if (type.equals("AGENT") && !row.getBoolean("conflicted"))
        agents.add(new PriorityHunt.Binding(id, row.getString("asset_uid"), since));
    });
    Map<String,String> singleOwner = new HashMap<>();
    owners.forEach((source,uids) -> {
      if (uids.size() == 1 && !conflicts.contains(source)) singleOwner.put(source,uids.iterator().next());
    });
    return new Sources(agents, registered, singleOwner);
  }

  private static Timestamp ts(Instant value) {
    return value == null ? null : Timestamp.from(value);
  }

  private static Instant instant(ResultSet row, String name) throws SQLException {
    var t = row.getTimestamp(name);
    return t == null ? null : t.toInstant();
  }
}
