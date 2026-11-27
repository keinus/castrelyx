package org.castrelyx.manager.hunt.v2;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Reads complete, warning-linked Router flow groups before consulting the same source's retained history. */
@Component
public class PriorityHuntNovelTelemetry {
  public record Snapshot(List<Map<String,Object>> flows, boolean limited, Instant lastRouterAt, boolean historyMissing) {}

  private record Pair(String sensor, String src, String dst) {}
  private record Service(int port, String protocol) {}
  private record Parent(String id, Instant at, String uid) {}
  private record Warning(String id, Instant at, String kind, String name, Service service) {}
  private record Candidate(Pair pair, Map<Parent,Warning> warnings) {}
  private record Source(String sensor, String src) {}
  private record History(int days, Set<String> destinations) {}
  private static final Duration PARENT_WINDOW = Duration.ofMinutes(30);
  private static final Duration BASELINE = Duration.ofDays(7);
  private static final int MIN_DAYS = 3, MIN_FLOWS = 20;
  private static final int PAIRS = 32, WARNED_PARENTS = 64, FLOWS_PER_PAIR = 1024;
  private static final String UTC_FORMAT = "'%Y-%m-%dT%H:%i:%S.%fZ','UTC'";
  private static final String ESTABLISHED = "('SF','S1','S2','S3','RSTO','RSTR')";
  // The authenticated Router producer exports Zeek's native record under raw.data.
  // Generic flow_id, audit target and display text belong to different namespaces.
  private static final String NATIVE_UID = "coalesce(nullIf(JSONExtractString(raw.event_json,'raw','data','uid'),''),"
      + "JSONExtractString(raw.event_json,'raw','data','conn','uid'))";
  private static final String NOTICE_NAME = "if(raw.event_type='zeek.weird',"
      + "JSONExtractString(raw.event_json,'raw','data','name'),JSONExtractString(raw.event_json,'raw','data','note'))";
  private static final String ZEEK = "JSONExtractString(raw.event_json,'log_family') IN ('','zeek')"
      + " AND coalesce(nullIf(JSONExtractString(raw.event_json,'raw','kind'),''),raw.event_type)=raw.event_type"
      + " AND coalesce(nullIf(JSONExtractString(raw.event_json,'raw','source'),''),substring(raw.event_type,6))=substring(raw.event_type,6)";
  private final HuntStorage storage;

  public PriorityHuntNovelTelemetry(HuntStorage storage) { this.storage = storage; }

  public Snapshot read(Instant from, Instant until, Instant asOf) {
    if (from == null || until == null || asOf == null || !from.isBefore(until)
        || Duration.between(from,until).compareTo(Duration.ofDays(31)) > 0)
      throw new IllegalArgumentException("조회 기간은 31일 이내여야 합니다.");
    return new Window(from, until, asOf).read();
  }

  private final class Window {
    final Instant from, until, asOf;
    final String table = HuntReadModel.table(storage.database());
    final boolean physical = storage.materialized();
    final String id = physical ? "raw.hunt2_id" : HuntReadModel.identity("raw");
    final String stored = physical ? "raw.hunt2_stored_at" : HuntReadModel.STORED_AT;
    final String request = "hunt-" + UUID.randomUUID();
    boolean limited, historyMissing;

    Window(Instant from, Instant until, Instant asOf) {
      this.from = from;
      this.until = until;
      this.asOf = asOf;
    }

    Snapshot read() {
      var coverage = new Query();
      var last = coverage.rows("SELECT toUnixTimestamp64Milli(maxOrNull(raw.observed_at)) AS last_ms "
          + coverage.scan("raw.event_type='zeek.conn'",from,until), "coverage").getFirst().get("last_ms");
      Instant lastRouter = last instanceof Number at ? Instant.ofEpochMilli(at.longValue()) : null;
      if (lastRouter == null) return new Snapshot(List.of(),false,null,false);
      var candidates = anchors();
      var groups = new LinkedHashMap<Pair,List<Map<String,Object>>>();
      // Keep both URL parameters and returned rows bounded without rescanning the window for each service.
      for (int start = 0; start < candidates.size();) {
        int end = start, parents = 0;
        while (end < candidates.size() && end - start < 8
            && parents + candidates.get(end).warnings.size() <= WARNED_PARENTS)
          parents += candidates.get(end++).warnings.size();
        loadFlows(candidates.subList(start,end), groups);
        start = end;
      }
      var result = new ArrayList<Map<String,Object>>();
      if (!groups.isEmpty()) {
        var previous = history(groups.keySet());
        groups.forEach((pair,flows) -> {
          var source = previous.get(new Source(pair.sensor,pair.src));
          if (source == null || source.days < MIN_DAYS) historyMissing = true;
          else if (!source.destinations.contains(pair.dst)) result.addAll(flows);
        });
      }
      return new Snapshot(List.copyOf(result),limited,lastRouter,historyMissing);
    }

    private List<Candidate> anchors() {
      var q = new Query();
      String parent = "tuple(p.proof,p.seen,p.src,p.dst,p.dport,p.proto,p.state,p.sport,p.uid)";
      String sql = """
          WITH warnings AS (
            SELECT raw.source_id AS sensor, %s AS uid, %s AS proof, raw.observed_at AS seen, raw.event_type AS kind,
              if(match(%s,'^[A-Za-z][A-Za-z0-9_.:-]{0,95}$'),%s,'') AS label
            %s AND match(uid,'^[A-Za-z0-9][A-Za-z0-9_.:-]{0,159}$') AND lower(uid) NOT IN ('null','none','unknown')
          ), parents AS (
            SELECT raw.source_id AS sensor, %s AS uid, %s AS proof, raw.observed_at AS seen,
              %s AS src, %s AS dst, %s AS dport, %s AS proto, %s AS state, %s AS sport
            %s AND (raw.source_id,uid) IN (SELECT sensor,uid FROM warnings)
          ), links AS (
            SELECT w.sensor AS sensor, w.proof AS notice_id, w.seen AS notice_at, w.kind AS notice_kind,
              if(uniqExact(w.label)=1,min(w.label),'') AS notice_name, any(%s) AS parent
            FROM parents AS p ALL INNER JOIN warnings AS w ON p.sensor=w.sensor AND p.uid=w.uid
            WHERE abs(dateDiff('millisecond',p.seen,w.seen))<=1800000
            GROUP BY w.sensor,w.proof,w.seen,w.kind HAVING uniqExact(%s)=1
          ), receipts AS (
            SELECT sensor,parent,argMin(tuple(notice_id,notice_at,notice_kind,notice_name),tuple(notice_at,notice_id,notice_kind)) AS receipt
            FROM links WHERE parent.2 >= %s AND parent.2 < %s AND parent.1 != notice_id
              AND parent.3 IS NOT NULL AND parent.4 IS NOT NULL AND parent.5>0 AND parent.8>0
              AND parent.6 IN ('tcp','udp') AND upper(parent.7) IN %s
            GROUP BY sensor,parent
          )
          SELECT sensor,parent.3 AS src_key,parent.4 AS dst_key,
            groupArray(%d)(tuple(parent.1,toUnixTimestamp64Milli(parent.2),parent.5,parent.6,
              receipt.1,toUnixTimestamp64Milli(receipt.2),receipt.3,parent.9,receipt.4)) AS refs
          FROM receipts GROUP BY sensor,src_key,dst_key ORDER BY sensor,src_key,dst_key LIMIT %d
          """.formatted(NATIVE_UID,id,NOTICE_NAME,NOTICE_NAME,q.scan("raw.event_type IN ('zeek.notice','zeek.weird')",from,until),
              NATIVE_UID,id,ip("src_ip"),ip("dst_ip"),port("dst_port"),"lower("+field("protocol")+")",
              field("connection_state"),port("src_port"),
              q.scan("raw.event_type='zeek.conn'",from.minus(PARENT_WINDOW),until.plus(PARENT_WINDOW)),
              parent,parent,q.time(from),q.time(until),ESTABLISHED,WARNED_PARENTS+1,PAIRS+1);
      var candidates = new ArrayList<Candidate>();
      var rows = q.rows(sql,"anchors");
      if (rows.size()>PAIRS) limited = true;
      for (var row : rows.subList(0,Math.min(PAIRS,rows.size()))) {
        var refs = (List<?>) row.get("refs");
        if (refs.size() > WARNED_PARENTS) { limited = true; continue; }
        var pair = new Pair((String)row.get("sensor"),(String)row.get("src_key"),(String)row.get("dst_key"));
        var destination = PriorityHuntCorrelator.address(pair.dst);
        if (destination == null || !PriorityHuntCorrelator.external(destination)) continue;
        var warnings = new LinkedHashMap<Parent,Warning>();
        for (Object item : refs) {
          var ref = (List<?>)item;
          var wire = new Parent((String)ref.get(0),millis(ref.get(1)),(String)ref.get(7));
          var service = new Service(((Number)ref.get(2)).intValue(),(String)ref.get(3));
          warnings.put(wire,new Warning((String)ref.get(4),millis(ref.get(5)),(String)ref.get(6),(String)ref.get(8),service));
        }
        candidates.add(new Candidate(pair,warnings));
      }
      return candidates;
    }

    private void loadFlows(List<Candidate> candidates, Map<Pair,List<Map<String,Object>>> groups) {
      var q = new Query();
      var services = new LinkedHashSet<String>();
      var parents = new ArrayList<String>();
      var alerts = new HashMap<Parent,Warning>();
      for (var candidate : candidates) {
        var pair = candidate.pair;
        String address = q.string(pair.sensor) + "," + q.string(pair.src) + "," + q.string(pair.dst);
        for (var entry : candidate.warnings.entrySet()) {
          var parent = entry.getKey();
          var service = entry.getValue().service;
          alerts.put(parent,entry.getValue());
          parents.add("(" + q.string(parent.id) + "," + q.time(parent.at) + "," + q.string(parent.uid) + ")");
          services.add("(" + address + "," + service.port + "," + q.string(service.protocol) + ")");
        }
      }
      String sql = """
          SELECT * FROM (
            SELECT * FROM (
              SELECT * FROM (
                SELECT formatDateTime(raw.observed_at,%s) AS at,%s AS id,raw.source_id AS source_id,
                  raw.source_type AS source_type,raw.event_type AS event_type,raw.asset_uid AS observed_asset_uid,
                  %s,%s AS src_key,%s AS dst_key,%s AS native_uid,(id,raw.observed_at,native_uid) IN (%s) AS warned
                %s AND (raw.source_id,src_key,dst_key,dst_port,protocol) IN (%s) AND upper(connection_state) IN %s
                ORDER BY warned DESC,raw.observed_at DESC,%s DESC,id,native_uid LIMIT 1 BY id
              ) ORDER BY warned DESC,at,id LIMIT 1 BY source_id,src_key,dst_key,if(native_uid='',id,native_uid)
            ) ORDER BY warned DESC,id LIMIT 1 BY source_id,src_key,dst_key,src_port,dst_port,protocol,at
          ) ORDER BY source_id,src_key,dst_key,at,id LIMIT %d BY source_id,src_key,dst_key
          """.formatted(UTC_FORMAT,id,PriorityHuntObservationFields.projection(physical,Set.of(),false),
              ip("src_ip"),ip("dst_ip"),NATIVE_UID,String.join(",",parents),q.scan("raw.event_type='zeek.conn'",from,until),
              String.join(",",services),ESTABLISHED,stored,FLOWS_PER_PAIR+1);
      var byPair = new LinkedHashMap<Pair,List<Map<String,Object>>>();
      for (var row : q.rows(sql,"flows")) {
        var pair = new Pair((String)row.get("source_id"),(String)row.remove("src_key"),(String)row.remove("dst_key"));
        row.remove("warned");
        String uid = (String)row.remove("native_uid");
        row.put("connection_uid",uid);
        var warning = alerts.get(new Parent((String)row.get("id"),Instant.parse((String)row.get("at")),uid));
        if (warning != null) {
          row.put("notice_id",warning.id);
          row.put("notice_at",warning.at.toString());
          row.put("notice_kind",warning.kind);
          if (!warning.name.isEmpty()) row.put("notice_name",warning.name);
        }
        byPair.computeIfAbsent(pair,unused -> new ArrayList<>()).add(row);
      }
      byPair.forEach((pair,rows) -> {
        // An incomplete series can appear regular after truncation. Exclude the entire affected pair.
        if (rows.size() > FLOWS_PER_PAIR) { limited = true; return; }
        var src = PriorityHuntCorrelator.address(pair.src);
        if (src == null) return;
        var outbound = rows.stream().filter(r -> PriorityHuntCorrelator.outbound(r,src)
            && PriorityHuntCorrelator.port(r.get("src_port"))>0).collect(Collectors.groupingBy(
                r -> new Service(((Number)r.get("dst_port")).intValue(),(String)r.get("protocol"))));
        for (var flows : outbound.values())
          if (flows.size()>=MIN_FLOWS && flows.stream().anyMatch(r -> r.containsKey("notice_id")))
            groups.computeIfAbsent(pair,unused -> new ArrayList<>()).addAll(flows);
      });
    }

    private Map<Source,History> history(Set<Pair> pairs) {
      var q = new Query();
      var sources = new LinkedHashSet<String>();
      var sensors = new LinkedHashSet<String>();
      var destinations = new ArrayList<String>();
      for (var pair : pairs) {
        String sensor = q.string(pair.sensor);
        sensors.add(sensor);
        String source = sensor + "," + q.string(pair.src);
        sources.add("(" + source + ")");
        destinations.add("(" + source + "," + q.string(pair.dst) + ")");
      }
      // Count distinct UTC activity dates, and retain only candidate destinations visited across all services.
      String sql = """
          WITH %s AS src_key,%s AS dst_key
          SELECT raw.source_id AS sensor,src_key,uniqExact(toDate(raw.observed_at,'UTC')) AS days,
            groupUniqArrayIf(assumeNotNull(dst_key),(raw.source_id,src_key,dst_key) IN (%s)) AS visited
          %s AND (raw.source_id,src_key) IN (%s) AND dst_key IS NOT NULL AND upper(%s) IN %s
          GROUP BY raw.source_id,src_key
          """.formatted(ip("src_ip"),ip("dst_ip"),String.join(",",destinations),
              q.scan("raw.event_type='zeek.conn' AND raw.source_id IN (" + String.join(",",sensors) + ")",
                  from.minus(BASELINE),from),String.join(",",sources),field("connection_state"),ESTABLISHED);
      var result = new HashMap<Source,History>();
      for (var row : q.rows(sql,"history")) {
        var visited = new HashSet<String>();
        for (Object dst : (List<?>)row.get("visited")) visited.add((String)dst);
        result.put(new Source((String)row.get("sensor"),(String)row.get("src_key")),
            new History(((Number)row.get("days")).intValue(),visited));
      }
      return result;
    }

    private String ip(String name) { return "toString(toIPv6OrNull(" + field(name) + "))"; }
    private String port(String name) { return "accurateCastOrNull(" + field(name) + ",'UInt16')"; }

    private String field(String name) {
      if (physical) return "raw.hunt2_" + name;
      String key = switch (name) {
        case "src_ip" -> "id.orig_h";
        case "dst_ip" -> "id.resp_h";
        case "connection_state" -> "conn_state";
        default -> null;
      };
      String fallback = HuntFields.require(name).expression();
      if (key == null) return fallback;
      String nativeField = "JSONExtractString(raw.event_json,'raw','data','" + key + "')";
      return "if(" + nativeField + "!=''," + nativeField + "," + fallback + ")";
    }

    private final class Query {
      final HuntSql sql = new HuntSql(storage.database());
      final Map<String,String> bound = new HashMap<>();
      String string(String value) { return bound.computeIfAbsent(value,v -> sql.parameter(v,"String")); }
      String time(Instant at) { return "fromUnixTimestamp64Milli(" + sql.parameter(Long.toString(at.toEpochMilli()),"Int64") + ")"; }
      String scan(String events, Instant start, Instant end) {
        String cutoff = time(asOf);
        // Parts written before ADD COLUMN still compute physical defaults using observed_at and event_json.
        // Keeping their dependencies in one read also works before an explicit MATERIALIZE COLUMN backfill.
        return "FROM " + table + " AS raw " + (physical ? "WHERE " : "PREWHERE ") + "raw.observed_at >= " + time(start) + " AND raw.observed_at < "
            + time(end) + " AND raw.observed_at <= " + cutoff + " AND raw.source_type='SECURITY_ROUTER' AND raw.source_id!='' AND "
            + events + (physical ? " AND " : " WHERE ") + stored + " <= " + cutoff + " AND " + ZEEK;
      }
      List<Map<String,Object>> rows(String query,String suffix) {
        return storage.readSmallBlocks(sql.statement(query + " FORMAT JSONEachRow"),request + "-" + suffix);
      }
    }
  }

  private static Instant millis(Object value) { return Instant.ofEpochMilli(((Number)value).longValue()); }
}
