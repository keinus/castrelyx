package org.castrelyx.manager.hunt.v2;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Discovers repeated Router services, checks retained source history, and reads complete novel groups. */
@Component
public class PriorityHuntNovelTelemetry {
  public record Snapshot(List<Map<String,Object>> flows, boolean limited, Instant lastRouterAt, boolean historyMissing,
                         long scanned, long sensorNotices, long excludedLocal, Map<String,Instant> sources,
                         Set<String> missingHistorySources) {
    public Snapshot {
      missingHistorySources = Set.copyOf(missingHistorySources);
    }
    public Snapshot(List<Map<String,Object>> flows, boolean limited, Instant lastRouterAt, boolean historyMissing,
                    long scanned, long sensorNotices, long excludedLocal, Map<String,Instant> sources) {
      this(flows,limited,lastRouterAt,historyMissing,scanned,sensorNotices,excludedLocal,sources,Set.of());
    }
    public Snapshot(List<Map<String,Object>> flows, boolean limited, Instant lastRouterAt, boolean historyMissing) {
      this(flows,limited,lastRouterAt,historyMissing,flows.size(),0,0,Map.of());
    }
  }

  private record Pair(String sensor, String src, String dst) {}
  private record Service(int port, String protocol) {}
  private record Parent(String id, Instant at, String uid) {}
  private record Warning(String id, Instant at, String kind, String name) {}
  private record Candidate(Pair pair, Set<Service> services, Map<Parent,Warning> warnings) {}
  private record Discovery(Map<Pair,Set<Service>> services, boolean overflow) {}
  private record Source(String sensor, String src) {}
  private record History(int days, Set<String> destinations) {}
  private record Tracked(PriorityHunt.Match match, Instant start, Instant end) {}
  private static final Duration PARENT_WINDOW = Duration.ofMinutes(30);
  private static final Duration BASELINE = Duration.ofDays(7);
  private static final int MIN_DAYS = 3, MIN_FLOWS = 20;
  private static final int PAIRS = 32, SERVICES_PER_PAIR = 32, WARNED_PARENTS = 64, FLOWS_PER_PAIR = 1024;
  private static final String UTC_FORMAT = "'%Y-%m-%dT%H:%i:%S.%fZ','UTC'";
  private static final String ESTABLISHED = "('SF','S1','S2','S3','RSTO','RSTR')";
  private static final String OUTBOUND_FLAGS = "lower(JSON_VALUE(raw.event_json,'$.raw.data.local_orig')) NOT IN ('false','0')"
      + " AND lower(JSON_VALUE(raw.event_json,'$.raw.data.local_resp')) NOT IN ('true','1')";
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

  public List<PriorityHunt.Match> explainPriorVisits(List<PriorityHunt.Match> tracked, Instant asOf) {
    if (tracked.size() > PAIRS) throw new IllegalArgumentException("한 번에 확인할 신규 목적지 사례가 너무 많습니다.");
    var scopes = new ArrayList<Tracked>();
    Instant floor = asOf.minus(Duration.ofDays(30));
    for (var match : tracked) {
      if (!Set.of("P3","P2").contains(match.priority()) || !PriorityHuntNovelDetector.KIND.equals(match.detectionKind())
          || match.evidence().stream().anyMatch(e -> "activity.explained".equals(e.kind()))) continue;
      var end = match.evidence().stream().filter(e -> PriorityHuntNovelDetector.BASELINE.equals(e.kind())
              && "CONTEXT".equals(e.relation()) && Objects.equals(match.observer(),e.source())
              && e.originId().startsWith("zeek.history:"))
          .min(Comparator.comparing(PriorityHunt.Evidence::at))
          .map(e -> PriorityHuntCorrelator.instant(e.originId().substring("zeek.history:".length()))).orElse(null);
      if (end == null || end.isAfter(match.firstSeenAt()) || end.isAfter(asOf) || !floor.isBefore(end)) continue;
      var start = end.minus(BASELINE);
      scopes.add(new Tracked(match,start.isBefore(floor) ? floor : start,end));
    }
    if (scopes.isEmpty()) return List.of();
    var earliest = scopes.stream().map(Tracked::start).min(Instant::compareTo).orElseThrow();
    var latest = scopes.stream().map(Tracked::end).max(Instant::compareTo).orElseThrow();
    return new Window(earliest,latest,asOf).priorVisits(scopes);
  }

  public PriorityHuntTelemetry.LateWindow late(Instant receivedAfter, Instant asOf, Instant liveFrom) {
    if (receivedAfter == null || asOf == null || liveFrom == null || liveFrom.isAfter(asOf))
      throw new IllegalArgumentException("잘못된 지연 수집 조회 구간입니다.");
    Instant floor = asOf.minus(Duration.ofDays(30)).plus(BASELINE);
    if (!receivedAfter.isBefore(asOf) || !floor.isBefore(liveFrom)) return null;
    return new Window(floor,liveFrom,asOf).late(receivedAfter);
  }

  public Snapshot read(Instant from, Instant until, Instant asOf) {
    return read(from,until,asOf,null);
  }

  public Snapshot read(Instant from, Instant until, Instant asOf, String source) {
    if (from == null || until == null || asOf == null || !from.isBefore(until)
        || Duration.between(from,until).compareTo(Duration.ofDays(31)) > 0)
      throw new IllegalArgumentException("조회 기간은 31일 이내여야 합니다.");
    if (source == null) return new Window(from,until,asOf).read();
    if (source.startsWith("AGENT:")) throw new IllegalArgumentException("Router 수집원만 조회할 수 있습니다.");
    String sensor = source.startsWith("SECURITY_ROUTER:") ? source.substring("SECURITY_ROUTER:".length()) : source;
    if (sensor.isBlank()) throw new IllegalArgumentException("Router 수집원 ID가 필요합니다.");
    return new Window(from,until,asOf,sensor).read();
  }

  private final class Window {
    final Instant from, until, asOf;
    final String sensor;
    final String table = HuntReadModel.table(storage.database());
    final boolean physical = storage.materialized();
    final String id = physical ? "raw.hunt2_id" : HuntReadModel.identity("raw");
    final String stored = physical ? "raw.hunt2_stored_at" : HuntReadModel.STORED_AT;
    final String request = "hunt-" + UUID.randomUUID();
    boolean limited;
    final Set<Pair> incomplete = new HashSet<>();

    Window(Instant from, Instant until, Instant asOf) {
      this(from,until,asOf,null);
    }
    Window(Instant from, Instant until, Instant asOf,String sensor) {
      this.from = from;
      this.until = until;
      this.asOf = asOf;
      this.sensor = sensor;
    }

    Snapshot read() {
      var q = new Query();
      String sensorNotice = PriorityHuntRouterNotices.sensorNoticeSql(NOTICE_NAME);
      var coverage = q.rows("""
          SELECT max(last_flow) AS last_ms,sum(flows) AS scanned,sum(health) AS sensor_notices,
            sum(warnings) AS security_notices,sum(local) AS local_count,
            groupArrayIf(1025)(tuple(sensor,last_flow),last_flow IS NOT NULL) AS sensors
          FROM (SELECT raw.source_id AS sensor,
            toUnixTimestamp64Milli(maxOrNullIf(raw.observed_at,raw.event_type='zeek.conn')) AS last_flow,
            countIf(raw.event_type='zeek.conn') AS flows,
            countIf(raw.event_type='zeek.conn' AND %s) AS local,
            uniqExactIf(%s,raw.event_type!='zeek.conn' AND %s) AS health,
            countIf(raw.event_type!='zeek.conn' AND NOT %s) AS warnings
            %s GROUP BY raw.source_id)
          """.formatted(PriorityHuntCorrelator.localTrafficSql(ip("dst_ip")),id,sensorNotice,sensorNotice,
              q.scan("raw.event_type IN ('zeek.conn','zeek.notice','zeek.weird')",from,until)),"coverage").getFirst();
      Instant lastRouter = coverage.get("last_ms") instanceof Number at ? millis(at) : null;
      var sources = new LinkedHashMap<String,Instant>();
      for (Object item : (List<?>)coverage.get("sensors")) {
        if (sources.size() == 1024) { limited = true; break; }
        var ref = (List<?>)item;
        sources.put((String)ref.getFirst(),millis(ref.get(1)));
      }
      long scanned = count(coverage,"scanned"), health = count(coverage,"sensor_notices"), local = count(coverage,"local_count");
      if (lastRouter == null)
        return new Snapshot(List.of(),limited,null,false,scanned,health,local,Map.copyOf(sources));
      var discovery = discover(Set.of());
      boolean hasWarnings = count(coverage,"security_notices") > 0;
      Map<Pair,Map<Parent,Warning>> warned = Map.of();
      if (discovery.overflow && hasWarnings) {
        // The first page may omit an older, corroborated service. Rank across all repeated services.
        warned = anchors(Map.of());
        if (!warned.isEmpty()) discovery = discover(warned.keySet());
      }
      var candidates = discovery.services;
      var missingHistorySources = new HashSet<String>();
      if (!candidates.isEmpty()) {
        var previous = history(candidates.keySet());
        candidates.entrySet().removeIf(entry -> {
          var pair = entry.getKey();
          var source = previous.get(new Source(pair.sensor,pair.src));
          if (source == null || source.days < MIN_DAYS) {
            missingHistorySources.add(pair.sensor);
            return true;
          }
          return source.destinations.contains(pair.dst);
        });
      }
      if (!discovery.overflow && hasWarnings && !candidates.isEmpty()) warned = anchors(candidates);
      var groups = new LinkedHashMap<Pair,List<Map<String,Object>>>();
      var novel = new ArrayList<Candidate>();
      for (var candidate : candidates.entrySet()) {
        var pair = candidate.getKey();
        if (incomplete.contains(pair)) { limited = true; continue; }
        novel.add(new Candidate(pair,candidate.getValue(),warned.getOrDefault(pair,Map.of())));
      }
      for (int start = 0; start < novel.size();) {
        int end = start, parents = 0;
        while (end < novel.size() && end - start < 8 && parents + novel.get(end).warnings.size() <= WARNED_PARENTS)
          parents += novel.get(end++).warnings.size();
        loadFlows(novel.subList(start,end), groups);
        start = end;
      }
      var result = new ArrayList<Map<String,Object>>();
      groups.values().forEach(result::addAll);
      return new Snapshot(List.copyOf(result),limited,lastRouter,!missingHistorySources.isEmpty(),scanned,health,local,
          Map.copyOf(sources),missingHistorySources);
    }

    private Map<Pair,Map<Parent,Warning>> anchors(Map<Pair,Set<Service>> candidates) {
      var q = new Query();
      var scopes = new LinkedHashSet<String>();
      var services = new ArrayList<String>();
      candidates.forEach((pair,options) -> {
        scopes.add(q.string(pair.sensor));
        for (var service : options) services.add(serviceTuple(q,pair,service));
      });
      String scope = scopes.isEmpty() ? "" : " AND raw.source_id IN (" + String.join(",",scopes) + ")";
      String eligible = services.isEmpty()
          ? "SELECT sensor,src_key,dst_key,dport,proto FROM (" + repeatedServices(q) + ")"
          : String.join(",",services);
      String parent = "tuple(p.proof,p.seen,p.src,p.dst,p.dport,p.proto,p.state,p.sport,p.uid,p.outbound)";
      String sql = """
          WITH warnings AS (
            SELECT raw.source_id AS sensor, %s AS uid, %s AS proof, raw.observed_at AS seen, raw.event_type AS kind,
              if(match(%s,'^[A-Za-z][A-Za-z0-9_.:-]{0,95}$'),%s,'') AS label
            %s AND NOT %s AND match(uid,'^[A-Za-z0-9][A-Za-z0-9_.:-]{0,159}$') AND lower(uid) NOT IN ('null','none','unknown')
          ), parents AS (
            SELECT raw.source_id AS sensor, %s AS uid, %s AS proof, raw.observed_at AS seen,
              %s AS src, %s AS dst, %s AS dport, %s AS proto, %s AS state, %s AS sport, (%s) AS outbound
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
              AND parent.3 IS NOT NULL AND %s AND parent.5>0 AND parent.8>0
              AND parent.6 IN ('tcp','udp') AND upper(parent.7) IN %s AND parent.10
              AND (sensor,parent.3,parent.4,parent.5,parent.6) IN (%s)
            GROUP BY sensor,parent
          )
          SELECT sensor,parent.3 AS src_key,parent.4 AS dst_key,
            groupArray(%d)(tuple(parent.1,toUnixTimestamp64Milli(parent.2),parent.9,
              receipt.1,toUnixTimestamp64Milli(receipt.2),receipt.3,receipt.4)) AS refs
          FROM receipts GROUP BY sensor,src_key,dst_key ORDER BY sensor,src_key,dst_key LIMIT %d
          """.formatted(NATIVE_UID,id,NOTICE_NAME,NOTICE_NAME,q.scan("raw.event_type IN ('zeek.notice','zeek.weird')"+scope,from,until),
              PriorityHuntRouterNotices.sensorNoticeSql(NOTICE_NAME),NATIVE_UID,id,ip("src_ip"),ip("dst_ip"),port("dst_port"),"lower("+field("protocol")+")",
              field("connection_state"),port("src_port"),OUTBOUND_FLAGS,
              q.scan("raw.event_type='zeek.conn'"+scope,from.minus(PARENT_WINDOW),until.plus(PARENT_WINDOW)),
              parent,parent,q.time(from),q.time(until),PriorityHuntCorrelator.publicDestinationSql("parent.4"),
              ESTABLISHED,eligible,WARNED_PARENTS+1,PAIRS);
      var warned = new LinkedHashMap<Pair,Map<Parent,Warning>>();
      for (var row : q.rows(sql,"anchors")) {
        var refs = (List<?>) row.get("refs");
        var pair = new Pair((String)row.get("sensor"),(String)row.get("src_key"),(String)row.get("dst_key"));
        if (refs.size() > WARNED_PARENTS) {
          incomplete.add(pair);
          warned.put(pair,Map.of());
          continue;
        }
        var destination = PriorityHuntCorrelator.address(pair.dst);
        if (destination == null || !PriorityHuntCorrelator.external(destination)) continue;
        var warnings = new LinkedHashMap<Parent,Warning>();
        for (Object item : refs) {
          var ref = (List<?>)item;
          var wire = new Parent((String)ref.get(0),millis(ref.get(1)),(String)ref.get(2));
          warnings.put(wire,new Warning((String)ref.get(3),millis(ref.get(4)),(String)ref.get(5),(String)ref.get(6)));
        }
        warned.put(pair,warnings);
      }
      return warned;
    }

    private String repeatedServices(Query q) {
      return """
          SELECT raw.source_id AS sensor,%s AS src_key,%s AS dst_key,%s AS dport,lower(%s) AS proto,
              max(raw.observed_at) AS latest
            %s AND src_key IS NOT NULL AND %s AND dport>0 AND %s>0 AND proto IN ('tcp','udp')
              AND upper(%s) IN %s AND %s
            GROUP BY sensor,src_key,dst_key,dport,proto HAVING uniqUpTo(%d)(raw.observed_at)>=%d
          """.formatted(ip("src_ip"),ip("dst_ip"),port("dst_port"),field("protocol"),
              q.scan("raw.event_type='zeek.conn'",from,until),PriorityHuntCorrelator.publicDestinationSql("dst_key"),
              port("src_port"),field("connection_state"),ESTABLISHED,OUTBOUND_FLAGS,MIN_FLOWS-1,MIN_FLOWS);
    }

    private Discovery discover(Set<Pair> warned) {
      var q = new Query();
      String priority = warned.isEmpty() ? "" : "(sensor,src_key,dst_key) IN (" + warned.stream()
          .map(p -> "(" + q.string(p.sensor) + "," + q.string(p.src) + "," + q.string(p.dst) + ")")
          .collect(Collectors.joining(",")) + ") DESC,";
      String sql = """
          SELECT sensor,src_key,dst_key,groupArray(%d)(tuple(dport,proto)) AS services FROM (%s)
          GROUP BY sensor,src_key,dst_key ORDER BY %s max(latest) DESC,sensor,src_key,dst_key LIMIT %d
          """.formatted(SERVICES_PER_PAIR+1,repeatedServices(q),priority,PAIRS+1);
      var found = new LinkedHashMap<Pair,Set<Service>>();
      var rows = q.rows(sql,"services");
      if (rows.size() > PAIRS) limited = true;
      for (var row : rows.subList(0,Math.min(PAIRS,rows.size()))) {
        var pair = new Pair((String)row.get("sensor"),(String)row.get("src_key"),(String)row.get("dst_key"));
        var services = (List<?>)row.get("services");
        if (services.size() > SERVICES_PER_PAIR) { limited = true; continue; }
        var options = new LinkedHashSet<Service>();
        for (Object item : services) {
          var ref = (List<?>)item;
          options.add(new Service(((Number)ref.get(0)).intValue(),(String)ref.get(1)));
        }
        found.put(pair,options);
      }
      return new Discovery(found,rows.size()>PAIRS);
    }

    private String serviceTuple(Query q,Pair pair,Service service) {
      return "(" + q.string(pair.sensor) + "," + q.string(pair.src) + "," + q.string(pair.dst) + ","
          + service.port + "," + q.string(service.protocol) + ")";
    }

    private void loadFlows(List<Candidate> candidates, Map<Pair,List<Map<String,Object>>> groups) {
      var q = new Query();
      var services = new LinkedHashSet<String>();
      var parents = new ArrayList<String>();
      var alerts = new HashMap<Parent,Warning>();
      for (var candidate : candidates) {
        var pair = candidate.pair;
        for (var service : candidate.services) services.add(serviceTuple(q,pair,service));
        for (var entry : candidate.warnings.entrySet()) {
          var parent = entry.getKey();
          alerts.put(parent,entry.getValue());
          parents.add("(" + q.string(parent.id) + "," + q.time(parent.at) + "," + q.string(parent.uid) + ")");
        }
      }
      String warned = parents.isEmpty() ? "0" : "(id,raw.observed_at,native_uid) IN (" + String.join(",",parents) + ")";
      String sql = """
          SELECT * FROM (
            SELECT * FROM (
              SELECT * FROM (
                SELECT formatDateTime(raw.observed_at,%s) AS at,%s AS id,raw.source_id AS source_id,
                  raw.source_type AS source_type,raw.event_type AS event_type,raw.asset_uid AS observed_asset_uid,
                  %s,%s AS src_key,%s AS dst_key,%s AS native_uid,%s AS warned
                %s AND (raw.source_id,src_key,dst_key,dst_port,protocol) IN (%s) AND upper(connection_state) IN %s AND %s
                ORDER BY warned DESC,raw.observed_at DESC,%s DESC,id,native_uid LIMIT 1 BY id
              ) ORDER BY warned DESC,at,id LIMIT 1 BY source_id,src_key,dst_key,if(native_uid='',id,native_uid)
            ) ORDER BY warned DESC,id LIMIT 1 BY source_id,src_key,dst_key,src_port,dst_port,protocol,at
          ) ORDER BY source_id,src_key,dst_key,at,id LIMIT %d BY source_id,src_key,dst_key
          """.formatted(UTC_FORMAT,id,PriorityHuntObservationFields.projection(physical,Set.of(),false),
              ip("src_ip"),ip("dst_ip"),NATIVE_UID,warned,q.scan("raw.event_type='zeek.conn'",from,until),
              String.join(",",services),ESTABLISHED,OUTBOUND_FLAGS,stored,FLOWS_PER_PAIR+1);
      var byPair = new LinkedHashMap<Pair,List<Map<String,Object>>>();
      for (var row : q.rows(sql,"flows")) {
        var pair = new Pair((String)row.get("source_id"),(String)row.remove("src_key"),(String)row.remove("dst_key"));
        row.remove("warned");
        String uid = (String)row.remove("native_uid");
        row.put("connection_uid",uid);
        row.put("baseline_until",from.toString());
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
          if (flows.size()>=MIN_FLOWS)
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

    private PriorityHuntTelemetry.LateWindow late(Instant after) {
      var q = new Query();
      String events = "(raw.event_type='zeek.conn' OR (raw.event_type IN ('zeek.notice','zeek.weird')"
          + " AND NOT " + PriorityHuntRouterNotices.sensorNoticeSql(NOTICE_NAME)
          + " AND match(" + NATIVE_UID + ",'^[A-Za-z0-9][A-Za-z0-9_.:-]{0,159}$')"
          + " AND lower(" + NATIVE_UID + ") NOT IN ('null','none','unknown')))";
      var row = q.rows("SELECT toUnixTimestamp64Milli(minOrNull(raw.observed_at)) AS first_ms,"
          + "toUnixTimestamp64Milli(maxOrNull(raw.observed_at)) AS last_ms "
          + q.scan(events,from,until) + " AND " + stored + ">" + q.time(after)
          + " AND " + q.recentParts(after),"late").getFirst();
      return row.get("first_ms") == null ? null : new PriorityHuntTelemetry.LateWindow(millis(row.get("first_ms")),millis(row.get("last_ms")));
    }

    private List<PriorityHunt.Match> priorVisits(List<Tracked> scopes) {
      var q = new Query();
      var items = new ArrayList<String>();
      for (var s : scopes) {
        var m = s.match;
        items.add("tuple(" + items.size() + "," + q.string(m.observer()) + "," + q.string(m.sourceIp())
            + "," + q.string(m.destinationIp()) + "," + q.time(s.start) + "," + q.time(s.end) + ")");
      }
      Instant firstCheck = scopes.stream().map(Tracked::end).min(Instant::compareTo).orElseThrow();
      String sql = """
          WITH scopes AS (SELECT item.1 AS idx,item.2 AS sensor,toString(toIPv6OrNull(item.3)) AS src_key,
              toString(toIPv6OrNull(item.4)) AS dst_key,item.5 AS start_at,item.6 AS end_at
            FROM (SELECT arrayJoin([%s]) AS item)),
          wires AS (SELECT raw.source_id AS sensor,%s AS src_key,%s AS dst_key,raw.observed_at AS seen,%s AS proof
            %s AND %s AND (sensor,src_key,dst_key) IN (SELECT sensor,src_key,dst_key FROM scopes) AND upper(%s) IN %s)
          SELECT s.idx AS idx,argMin(w.proof,tuple(w.seen,w.proof)) AS proof,toUnixTimestamp64Milli(min(w.seen)) AS at_ms
          FROM wires AS w ALL INNER JOIN scopes AS s ON w.sensor=s.sensor AND w.src_key=s.src_key AND w.dst_key=s.dst_key
          WHERE w.seen>=s.start_at AND w.seen<s.end_at GROUP BY s.idx
          """.formatted(String.join(",",items),ip("src_ip"),ip("dst_ip"),id,q.scan("raw.event_type='zeek.conn'",from,until),
              q.recentParts(firstCheck),field("connection_state"),ESTABLISHED);
      var result = new ArrayList<PriorityHunt.Match>();
      for (var row : q.rows(sql,"counterevidence")) {
        var match = scopes.get(((Number)row.get("idx")).intValue()).match;
        String proof = (String)row.get("proof");
        var at = millis(row.get("at_ms"));
        var evidence = new ArrayList<>(match.evidence());
        evidence.add(new PriorityHunt.Evidence(proof,match.observer(),"activity.explained",at,
            "뒤늦게 수집된 Zeek 기록에서 같은 Router와 출발지의 이전 목적지 방문을 확인했습니다.",
            "COUNTEREVIDENCE",PriorityHuntCorrelator.eventOrigin(match.observer(),proof,at)));
        result.add(new PriorityHunt.Match(match.groupKey(),"이전 방문이 확인된 목적지로 주기적 통신",match.assetUid(),
            match.assetName(),match.sourceIp(),match.destinationIp(),match.observer(),"P3","LOW",match.firstSeenAt(),
            match.lastSeenAt(),match.flowCount(),List.of("최초 판정 이후 같은 Router와 출발지에서 이 목적지를 방문한 과거 연결을 확인했습니다."),
            match.gaps(),evidence,match.flowIds(),match.detectionKind(),match.subjectType(),match.subject(),
            match.attribution(),match.candidateAssets()));
      }
      return List.copyOf(result);
    }

    private String ip(String name) { return "toString(toIPv6OrNull(" + field(name) + "))"; }
    private String port(String name) {
      String canonical = "accurateCastOrNull(" + field(name) + ",'UInt16')";
      if (physical) return canonical;
      String key = name.equals("src_port") ? "id.orig_p" : "id.resp_p";
      return "coalesce(accurateCastOrNull(JSONExtractRaw(raw.event_json,'raw','data','" + key + "'),'UInt16'),"
          + canonical + ")";
    }

    private String field(String name) {
      if (physical) return "raw.hunt2_" + name;
      String key = switch (name) {
        case "src_ip" -> "id.orig_h";
        case "dst_ip" -> "id.resp_h";
        case "connection_state" -> "conn_state";
        case "protocol" -> "proto";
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
      String recentParts(Instant since) {
        // A part can have been merged since the last read. The observation and stored timestamps decide eligibility.
        return "raw._part IN (SELECT name FROM system.parts WHERE database=" + string(storage.database())
            + " AND table='manager_events' AND modification_time>=" + time(since.minus(Duration.ofMinutes(2))) + ")";
      }
      String scan(String events, Instant start, Instant end) {
        String cutoff = time(asOf);
        // Parts written before ADD COLUMN still compute physical defaults using observed_at and event_json.
        // Keeping their dependencies in one read also works before an explicit MATERIALIZE COLUMN backfill.
        return "FROM " + table + " AS raw " + (physical ? "WHERE " : "PREWHERE ") + "raw.observed_at >= " + time(start) + " AND raw.observed_at < "
            + time(end) + " AND raw.observed_at <= " + cutoff + " AND raw.source_type='SECURITY_ROUTER' AND raw.source_id!='' AND "
            + events + (sensor == null ? "" : " AND raw.source_id=" + string(sensor))
            + (physical ? " AND " : " WHERE ") + stored + " <= " + cutoff + " AND " + ZEEK;
      }
      List<Map<String,Object>> rows(String query,String suffix) {
        return storage.readSmallBlocks(sql.statement(query + " FORMAT JSONEachRow"),request + "-" + suffix);
      }
    }
  }

  private static Instant millis(Object value) { return Instant.ofEpochMilli(((Number)value).longValue()); }
  private static long count(Map<String,Object> row, String field) { return ((Number)row.get(field)).longValue(); }
}
