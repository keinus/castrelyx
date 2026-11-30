package org.castrelyx.manager.hunt.v2;

import static org.castrelyx.manager.hunt.v2.PriorityHunt.*;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Source-specific evidence of inspected and deferred half-open time ranges. */
@Component
public class PriorityHuntSourceLedger {
  private static final Duration RETENTION = PriorityHuntRanges.HISTORY;
  private static final long MAX_SLICE_SECONDS = 300;
  private final JdbcTemplate db;

  public PriorityHuntSourceLedger(JdbcTemplate db) { this.db = db; }

  public record Retry(Instant from, Instant until, String source) {}

  // Confirmed work survives a second limited query over the same time. Only a targeted
  // recheck can retire an outstanding clip with an explicit field/source availability result.
  private enum State {
    WAITING, DELAYED, PARTIAL, FAILED, CLIPPED, READY;

    static State of(SourceCoverage source) {
      if (source.status() == null) return PARTIAL;
      if ("PARTIAL".equals(source.status()) && source.message() != null
          && (source.message().contains("조회가 제한") || source.message().contains("조회 한도"))) return CLIPPED;
      return switch (source.status()) {
        case "READY" -> READY;
        case "WAITING" -> WAITING;
        case "DELAYED" -> DELAYED;
        case "FAILED" -> FAILED;
        default -> PARTIAL;
      };
    }
  }
  private record Segment(Instant from, Instant until, State state) {}
  private record Input(String source, List<Segment> spans) {}
  private record Candidate(String source, String key, Instant cursor, Instant lastRetry, int failures) {}

  @Transactional
  public void record(String scope, Instant at, List<Coverage> measurements) {
    Instant end = millis(at), floor = end.minus(RETENTION);
    prune(floor);
    var inputs = new TreeMap<String,Input>();
    for (var measurement : measurements) {
      if (measurement.from() == null || measurement.until() == null) continue;
      Instant from = later(millis(measurement.from()),floor), until = earlier(millis(measurement.until()),end);
      if (!from.isBefore(until)) continue;
      for (var source : measurement.sources()) {
        if (source.source() == null || source.source().isBlank()) continue;
        String key = HuntWorkspace.hash(source.source());
        inputs.computeIfAbsent(key,k -> new Input(source.source(),new ArrayList<>())).spans()
            .add(new Segment(from,until,State.of(source)));
      }
    }
    if (inputs.isEmpty()) return;
    var sources = new ArrayList<Object[]>();
    inputs.forEach((key,input) -> sources.add(new Object[]{scope,key,input.source(),ts(end),
        ts(input.spans().stream().map(Segment::until).max(Instant::compareTo).orElseThrow())}));
    db.batchUpdate("""
        insert into hunt_priority_source_ledger(scope_id,source_key,source_id,first_recorded_at,latest_until) values(?,?,?,?,?)
        on duplicate key update latest_until=greatest(latest_until,values(latest_until))
        """,sources);
    save(scope,inputs,null);
  }

  /** A read-only selection. The owner publishes its result in the same fenced transaction as the hunt. */
  @Transactional(readOnly=true)
  public Retry retry(String scope, Instant now) {
    Instant end=millis(now), floor=end.minus(RETENTION);
    var choices=db.query("""
        select s.source_id,s.source_key,s.retry_cursor,s.last_retry_at,s.failures
        from hunt_priority_source_ledger s
        where s.scope_id=? and (s.retry_after is null or s.retry_after<=?) and exists (
          select 1 from hunt_priority_source_intervals i where i.scope_id=s.scope_id and i.source_key=s.source_key
          and i.coverage_state='CLIPPED' and i.range_until>? and i.range_from<?)
        order by coalesce(s.last_retry_at,s.first_recorded_at),s.source_key limit 1
        """,(r,n) -> candidate(r),scope,ts(end),ts(floor),ts(end));
    if (choices.isEmpty()) return null;
    var chosen=choices.getFirst();
    Instant cursor=chosen.cursor()==null ? floor : later(chosen.cursor(),floor);
    var next=nextClip(scope,chosen.key(),cursor,end);
    if (next.isEmpty() && cursor.isAfter(floor)) {
      cursor=floor;
      next=nextClip(scope,chosen.key(),cursor,end);
    }
    if (next.isEmpty()) return null;
    var clip=next.getFirst();
    Instant from=later(clip.from(),cursor);
    long seconds=Math.max(30,MAX_SLICE_SECONDS >> Math.min(4,chosen.failures()));
    return new Retry(from,earlier(earlier(clip.until(),end),from.plusSeconds(seconds)),chosen.source());
  }

  private List<Segment> nextClip(String scope,String key,Instant cursor,Instant end) {
    return db.query("""
        select range_from,range_until from hunt_priority_source_intervals
        where scope_id=? and source_key=? and coverage_state='CLIPPED' and range_until>? and range_from<?
        order by range_from limit 1
        """,(r,n) -> new Segment(r.getTimestamp(1).toInstant(),r.getTimestamp(2).toInstant(),State.CLIPPED),
        scope,key,ts(cursor),ts(end));
  }

  @Transactional
  public void retried(String scope, Retry range, Instant at, Coverage result) {
    Instant end=millis(at), floor=end.minus(RETENTION);
    if (range==null || !range.from().isBefore(range.until()) || !range.until().isAfter(floor)) return;
    String key=HuntWorkspace.hash(range.source());
    var entries=db.query("""
        select source_id,source_key,retry_cursor,last_retry_at,failures from hunt_priority_source_ledger
        where scope_id=? and source_key=? for update
        """,(r,n) -> candidate(r),scope,key);
    if (entries.isEmpty()) return;
    var current=entries.getFirst();
    if (current.lastRetry()!=null && !current.lastRetry().isBefore(end)) return;
    Instant start=later(range.from(),floor), stop=earlier(range.until(),end);
    if (!start.isBefore(stop)) return;
    var clips=db.query("""
        select range_from,range_until from hunt_priority_source_intervals
        where scope_id=? and source_key=? and coverage_state='CLIPPED' and range_until>? and range_from<?
        order by range_from
        """,(r,n) -> new Segment(r.getTimestamp(1).toInstant(),r.getTimestamp(2).toInstant(),State.CLIPPED),
        scope,key,ts(start),ts(stop));
    if (clips.isEmpty()) return;
    var resolved=new ArrayList<Segment>();
    if (result!=null && result.from()!=null && result.until()!=null) {
      var observed=result.sources().stream().filter(s -> range.source().equals(s.source()))
          .map(State::of).max(Comparator.naturalOrder()).orElse(State.FAILED);
      if (observed!=State.FAILED && observed!=State.CLIPPED) {
        Instant from=later(millis(result.from()),start);
        Instant until=earlier(millis(result.until()),stop);
        for (var clip:clips) {
          Instant lo=later(from,clip.from()), hi=earlier(until,clip.until());
          if (lo.isBefore(hi)) resolved.add(new Segment(lo,hi,observed));
        }
      }
    }
    if (!resolved.isEmpty()) save(scope,Map.of(key,new Input(range.source(),resolved)),key);
    int failures=resolved.isEmpty()? Math.min(6,current.failures()+1) : 0;
    long delay=Math.min(1800,60L << Math.max(0,failures-1));
    db.update("""
        update hunt_priority_source_ledger set last_retry_at=?,retry_after=?,retry_cursor=?,failures=?
        where scope_id=? and source_key=?
        """,ts(end),ts(end.plusSeconds(delay)),ts(range.until()),failures,scope,key);
  }

  private static Candidate candidate(ResultSet row) throws java.sql.SQLException {
    var cursor=row.getTimestamp("retry_cursor");
    var last=row.getTimestamp("last_retry_at");
    return new Candidate(row.getString("source_id"),row.getString("source_key"),
        cursor==null?null:cursor.toInstant(),last==null?null:last.toInstant(),row.getInt("failures"));
  }

  private void prune(Instant floor) {
    db.update("delete from hunt_priority_source_ledger where latest_until<=?",ts(floor));
    db.update("delete from hunt_priority_source_intervals where range_until<=?",ts(floor));
    db.update("update hunt_priority_source_intervals set range_from=? where range_from<? and range_until>?",
        ts(floor),ts(floor),ts(floor));
  }

  private void save(String scope,Map<String,Input> inputs,String recheckedKey) {
    // Live and historical measurements may be weeks apart. Read only the touched time bands
    // and their adjacent endpoints, including several sources in the same SQL statement.
    var bands=new TreeMap<Instant,Instant>();
    inputs.values().forEach(input -> input.spans().forEach(s -> bands.merge(s.from(),s.until(),PriorityHuntSourceLedger::later)));
    var params=new ArrayList<Object>();
    params.add(scope);
    String singleSource="";
    if (recheckedKey!=null) { singleSource=" and source_key=?"; params.add(recheckedKey); }
    var conditions=new StringJoiner(" or ");
    bands.forEach((from,until) -> {
      conditions.add("(range_until>=? and range_from<=?)");
      params.add(ts(from)); params.add(ts(until));
    });
    var existing=new HashMap<String,List<Segment>>();
    db.query("select source_key,range_from,range_until,coverage_state from hunt_priority_source_intervals where scope_id=?"
        +singleSource+" and ("+conditions+")", (ResultSet r) -> {
          String key=r.getString(1);
          if (inputs.containsKey(key)) existing.computeIfAbsent(key,k -> new ArrayList<>()).add(
              new Segment(r.getTimestamp(2).toInstant(),r.getTimestamp(3).toInstant(),State.valueOf(r.getString(4))));
        },params.toArray());
    var deletes=new ArrayList<Object[]>();
    var writes=new ArrayList<Object[]>();
    inputs.forEach((key,input) -> {
      var old=existing.getOrDefault(key,List.of());
      var positions=new HashMap<Instant,Segment>();
      old.forEach(s -> positions.put(s.from(),s));
      var merged=merge(old,input.spans(),recheckedKey!=null);
      for (var span:merged) {
        if (!span.equals(positions.remove(span.from())))
          writes.add(new Object[]{scope,key,ts(span.from()),ts(span.until()),span.state().name()});
      }
      positions.keySet().forEach(from -> deletes.add(new Object[]{scope,key,ts(from)}));
    });
    if (!deletes.isEmpty())
      db.batchUpdate("delete from hunt_priority_source_intervals where scope_id=? and source_key=? and range_from=?",deletes);
    if (!writes.isEmpty()) db.batchUpdate("""
        insert into hunt_priority_source_intervals(scope_id,source_key,range_from,range_until,coverage_state)
        values(?,?,?,?,?) on duplicate key update range_until=values(range_until),coverage_state=values(coverage_state)
        """,writes);
  }

  private static List<Segment> merge(List<Segment> existing,List<Segment> input,boolean targeted) {
    // A null boundary marks an unexamined gap. Within one cycle live availability takes
    // priority over replay availability, while complete, source-specific evidence always wins.
    var timeline=new TreeMap<Instant,State>();
    existing.stream().sorted(Comparator.comparing(Segment::from)).forEach(s -> {
      timeline.put(s.from(),s.state());
      timeline.put(s.until(),null);
    });
    for (var measurement:input.reversed()) {
      split(timeline,measurement.from());
      split(timeline,measurement.until());
      timeline.subMap(measurement.from(),true,measurement.until(),false).replaceAll((time,old) -> {
        if (old==State.READY || measurement.state()==State.READY) return State.READY;
        if (old==State.CLIPPED && !targeted) return State.CLIPPED;
        return measurement.state();
      });
    }
    var spans=new ArrayList<Segment>();
    Instant from=null;
    State state=null;
    for (var boundary:timeline.entrySet()) {
      if (boundary.getValue()==state) continue;
      if (state!=null) spans.add(new Segment(from,boundary.getKey(),state));
      from=boundary.getKey();
      state=boundary.getValue();
    }
    return spans;
  }
  private static void split(NavigableMap<Instant,State> timeline,Instant at) {
    if (timeline.containsKey(at)) return;
    var before=timeline.floorEntry(at);
    timeline.put(at,before==null ? null : before.getValue());
  }
  private static Instant millis(Instant i) { return i.truncatedTo(ChronoUnit.MILLIS); }
  private static Instant earlier(Instant a,Instant b) { return a.isBefore(b)?a:b; }
  private static Instant later(Instant a,Instant b) { return a.isAfter(b)?a:b; }
  private static Timestamp ts(Instant i) { return Timestamp.from(i); }
}
