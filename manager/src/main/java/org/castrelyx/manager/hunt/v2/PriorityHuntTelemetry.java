package org.castrelyx.manager.hunt.v2;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Bounded event-time reads over the canonical, authenticated ingestion paths. */
@Component
public class PriorityHuntTelemetry {
  private static final int EVENT_LIMIT = 4096;
  private static final int ACTIVITY_FAMILY_LIMIT = EVENT_LIMIT / 3;
  private static final int SENSOR_LIMIT = 1024;
  private static final int SOURCES_PER_READ = 32;
  private static final int MAX_EVENT_READS = 128;
  private static final int MAX_RETAINED_ROWS = EVENT_LIMIT * 8;
  private static final String UTC_FORMAT = "'%Y-%m-%dT%H:%i:%S.%fZ','UTC'";
  private static final String AGENT = "raw.source_type='AGENT'";
  private static final String ROUTER = "raw.source_type='SECURITY_ROUTER'";
  private static final String WIRE = "raw.source_type IN ('SECURITY_ROUTER','AGENT')";
  private static final String ROUTER_FLOW = "(" + ROUTER + " AND raw.event_type='zeek.conn')";
  private static final String PROCESS_NETWORK = "(" + AGENT + " AND raw.event_type='process.network')";
  private static final String FAILURE = "raw.event_type IN ('auth.login.failure','pam.authentication.failure')";
  private static final String LOGINS = "("+ FAILURE + " OR raw.event_type='auth.login.success')";
  private static final String ACTIVITY = "(" + LOGINS + " OR raw.event_type IN ('auth.privilege.sudo',"
      + "'auth.privilege.assigned','account.privilege.add','process.start','process.network'))";
  private static final String DOMAIN = "((" + WIRE + " AND raw.event_type IN "
      + "('zeek.dns','zeek.ssl','zeek.http','suricata.dns','suricata.tls','suricata.http')) OR ("
      + AGENT + " AND raw.event_type='process.dns'))";
  private static final String HASH = "((" + WIRE + " AND raw.event_type IN ('suricata.fileinfo','zeek.files')) OR ("
      + AGENT + " AND raw.event_type IN ('process.start','file.hash')))";
  private enum Lane { IP, INDICATORS, ACTIVITY }
  private record Source(String key,long events) {}
  private final HuntStorage storage;
  private volatile Instant retryRawReceiptsAt = Instant.MIN;

  public PriorityHuntTelemetry(HuntStorage storage) { this.storage = storage; }

  /** Seven-column and materialized schemas share IDs, ingestion cutoff and source scoping. */
  public PriorityHunt.Telemetry read(Instant from, Instant until, Instant asOf, Collection<String> ips) {
    validateWindow(from, until, asOf);
    if (ips == null || ips.size() > 100) throw new IllegalArgumentException("목적지는 최대 100개입니다.");
    var values = new TreeSet<String>();
    for (var ip : ips) {
      if (ip == null) throw new IllegalArgumentException("목적지 IP 주소가 비어 있습니다.");
      values.add(PriorityHuntIntel.literalIp(ip));
    }
    var window = new Window(from, until, asOf);
    return window.read(Lane.IP, ipPredicate(window.sql, values), Set.of(),null);
  }

  public PriorityHunt.Telemetry readIndicators(Instant from, Instant until, Instant asOf, List<PriorityHunt.Indicator> indicators) {
    return readIndicators(from,until,asOf,indicators,null);
  }

  public PriorityHunt.Telemetry readIndicators(Instant from, Instant until, Instant asOf,
      List<PriorityHunt.Indicator> indicators, String source) {
    validateWindow(from, until, asOf);
    validateSource(source,false);
    if (indicators == null) throw new IllegalArgumentException("위협 지표 목록이 필요합니다.");
    Map<String,Set<String>> groups = Map.of("ip", new TreeSet<>(), "domain", new TreeSet<>(), "sha256", new TreeSet<>());
    int distinct = 0;
    for (var item : indicators) {
      if (item == null || item.type() == null || !groups.containsKey(item.type()) || item.value() == null)
        throw new IllegalArgumentException("지원하지 않는 위협 지표입니다.");
      if (groups.get(item.type()).add(PriorityHuntIntel.canonical(item.type(),item.value())) && ++distinct > 100)
        throw new IllegalArgumentException("서로 다른 위협 지표는 최대 100개입니다.");
    }
    var window = new Window(from, until, asOf);
    var predicates = new LinkedHashMap<String,String>();
    String ips = ipPredicate(window.sql, groups.get("ip"));
    if (!ips.isEmpty()) predicates.put("ip",ips);
    if (!groups.get("domain").isEmpty()) {
      String domains = parameters(window.sql, groups.get("domain"), false);
      predicates.put("domain","(" + DOMAIN + " AND (dns_query IN (" + domains + ") OR tls_server_name IN ("
          + domains + ") OR http_host IN (" + domains + ")))");
    }
    if (!groups.get("sha256").isEmpty())
      predicates.put("sha256","(" + HASH + " AND observed_sha256 IN (" + parameters(window.sql,groups.get("sha256"),false) + "))");
    return window.read(Lane.INDICATORS, String.join(" OR ",predicates.values()), predicates.keySet(),source);
  }

  public PriorityHunt.Telemetry readActivity(Instant from, Instant until, Instant asOf) {
    return readActivity(from,until,asOf,null);
  }

  public PriorityHunt.Telemetry readActivity(Instant from, Instant until, Instant asOf, String source) {
    validateWindow(from, until, asOf);
    validateSource(source,true);
    var window = new Window(from, until, asOf);
    return window.read(Lane.ACTIVITY, AGENT + " AND " + ACTIVITY, Set.of(),source);
  }

  private static void validateSource(String source,boolean agentOnly) {
    if (source == null) return;
    int split = source.indexOf(':');
    if (split<0 || source.substring(split+1).isBlank()
        || !(source.startsWith("AGENT:") || !agentOnly && source.startsWith("SECURITY_ROUTER:")))
      throw new IllegalArgumentException("지원하지 않는 헌팅 수집원입니다.");
  }

  /** Canonical event-time bounds to revisit. A raw receipt can request a lookup but supplies no case evidence. */
  public record LateWindow(Instant first, Instant last) {
    static LateWindow union(LateWindow left, LateWindow right) {
      if (left == null) return right;
      if (right == null) return left;
      return new LateWindow(left.first.isBefore(right.first) ? left.first : right.first, latest(left.last,right.last));
    }
  }

  public LateWindow lateActivity(Instant receivedAfter, Instant asOf, Instant liveFrom) {
    if (receivedAfter == null || asOf == null || liveFrom == null || liveFrom.isAfter(asOf))
      throw new IllegalArgumentException("잘못된 지연 수집 조회 구간입니다.");
    Instant floor = asOf.minus(Duration.ofDays(30));
    if (!receivedAfter.isBefore(asOf) || !floor.isBefore(liveFrom)) return null;
    var window = new Window(floor,liveFrom,asOf);
    // The canonical writer stamps stored_at before inserting. A merge can rescan an old part,
    // while the bounded stored_at interval still decides whether the record actually arrived late.
    String recentParts = "SELECT name FROM system.parts WHERE database=" + window.sql.parameter(storage.database(),"String")
        + " AND table='manager_events' AND modification_time >= " + window.time(receivedAfter.minus(Duration.ofMinutes(2)));
    String query = boundsOf("raw.observed_at") + " FROM " + window.table
        + " AS raw WHERE " + window.range + " AND " + AGENT + " AND raw.source_id!='' AND " + ACTIVITY
        + " AND raw._part IN (" + recentParts + ") AND " + window.stored + " > " + window.time(receivedAfter) + " FORMAT JSONEachRow";
    LateWindow stamped = bounds(window,query,"-late");
    if (asOf.isBefore(retryRawReceiptsAt) || storage.rawTable() == null || storage.rawTable().isBlank()) return stamped;
    try {
      // Logparser writes its receipt before the canonical rows. Overlap short writer delays across ticks.
      String receipts = window.sql.parameter(storage.database(),"Identifier") + "." + window.sql.parameter(storage.rawTable(),"Identifier");
      String source = "SELECT source_id,arrayJoin(JSONExtractArrayRaw(event_json,'telemetry','events')) AS descriptor FROM "
          + receipts + " PREWHERE received_at > " + window.time(receivedAfter.minus(Duration.ofMinutes(2)))
          + " AND received_at <= " + window.time(asOf) + " AND item_kind='event' AND source_id!=''";
      String descriptors = "SELECT parseDateTime64BestEffortOrNull(JSONExtractString(descriptor,'observed_at'),3,'UTC') AS observed_at,"
          + "JSONExtractString(descriptor,'event_type') AS event_type FROM (" + source + ")"
          + " WHERE JSONExtractString(descriptor,'source_type')='AGENT' AND JSONExtractString(descriptor,'source_id')=source_id";
      String raw = boundsOf("raw.observed_at") + " FROM (" + descriptors + ") AS raw WHERE " + ACTIVITY
          + " AND raw.observed_at >= " + window.time(floor) + " AND raw.observed_at < " + window.time(liveFrom)
          + " FORMAT JSONEachRow";
      return LateWindow.union(stamped,bounds(window,raw,"-receipts"));
    } catch (IllegalStateException unavailable) {
      // Canonical-only installations or readers without raw-table access still have the rotating legacy sweep.
      retryRawReceiptsAt = asOf.plus(Duration.ofMinutes(10));
      return stamped;
    }
  }

  /** One bounded event-time slice, independent of part merges, original receipt availability and writer delay. */
  LateWindow unstampedActivity(Instant from, Instant until, Instant asOf) {
    validateWindow(from,until,asOf);
    var window = new Window(from,until,asOf);
    String query = boundsOf("raw.observed_at") + " FROM " + window.table + " AS raw PREWHERE raw.observed_at >= "
        + window.time(from) + " AND raw.observed_at < " + window.time(until)
        + " AND " + AGENT + " AND " + ACTIVITY + " WHERE raw.source_id!='' AND "
        + "isNull(parseDateTime64BestEffortOrNull(JSONExtractString(raw.event_json,'stored_at'),3,'UTC')) FORMAT JSONEachRow";
    return bounds(window,query,"-unstamped");
  }

  private static String boundsOf(String field) {
    return "SELECT formatDateTime(minOrNull(" + field + ")," + UTC_FORMAT + ") AS first_at,"
        + "formatDateTime(maxOrNull(" + field + ")," + UTC_FORMAT + ") AS last_at";
  }

  private LateWindow bounds(Window window,String query,String suffix) {
    var row = storage.readSmallBlocks(window.sql.statement(query),window.request + suffix).getFirst();
    return row.get("first_at") instanceof String first
        ? new LateWindow(Instant.parse(first),Instant.parse((String) row.get("last_at"))) : null;
  }

  private static void validateWindow(Instant from, Instant until, Instant asOf) {
    if (from == null || until == null || asOf == null || !from.isBefore(until)
        || Duration.between(from, until).compareTo(Duration.ofDays(31)) > 0)
      throw new IllegalArgumentException("조회 기간은 31일 이내여야 합니다.");
  }

  private static String parameters(HuntSql sql, Set<String> values, boolean ip) {
    return values.stream().map(v -> sql.parameter(v,"String"))
        .map(p -> ip ? "toIPv6OrNull(" + p + ")" : p).collect(Collectors.joining(","));
  }

  private static String ipPredicate(HuntSql sql, Set<String> values) {
    if (values.isEmpty()) return "";
    return "((" + ROUTER_FLOW + " OR " + PROCESS_NETWORK + ") AND toIPv6OrNull(dst_ip) IN ("
        + parameters(sql, values, true) + "))";
  }

  private final class Window {
    final HuntSql sql = new HuntSql(storage.database());
    final String table = HuntReadModel.table(storage.database());
    final boolean physical = storage.materialized();
    final String stored = physical ? "raw.hunt2_stored_at" : HuntReadModel.STORED_AT;
    final String id = physical ? "raw.hunt2_id" : HuntReadModel.identity("raw");
    final String request = "hunt-" + UUID.randomUUID();
    final String range;
    final long minute;
    Window(Instant from, Instant until, Instant asOf) {
      minute = asOf.getEpochSecond()/60;
      String cutoff = time(asOf);
      range = "raw.observed_at >= " + time(from) + " AND raw.observed_at < " + time(until)
          + " AND raw.observed_at <= " + cutoff + " AND " + stored + " <= " + cutoff;
    }

    String time(Instant instant) {
      return "parseDateTime64BestEffort(" + sql.parameter(instant.toString(),"String") + ",3,'UTC')";
    }

    PriorityHunt.Telemetry read(Lane lane, String predicate, Set<String> indicatorTypes,String selected) {
      var signals = new LinkedHashMap<String,String>();
      if (lane != Lane.INDICATORS) {
        String login = AGENT + " AND " + LOGINS, network = PROCESS_NETWORK;
        if (lane == Lane.ACTIVITY) {
          login += " AND " + PriorityHuntObservationFields.identifiableLogin(physical);
          network += " AND " + PriorityHuntObservationFields.linkedSocket(physical);
          signals.put("AUTH_SESSION", AGENT + " AND raw.event_type='auth.login.success' AND "
              + PriorityHuntObservationFields.linkedLogin(physical));
        }
        signals.put("AUTH",login);
        signals.put("PROCESS_NETWORK",network);
      }
      if (lane == Lane.IP || indicatorTypes.contains("ip")) signals.put("ROUTER_FLOW", ROUTER_FLOW);
      if (indicatorTypes.contains("domain"))
        signals.put("DOMAIN", DOMAIN + " AND (" + PriorityHuntObservationFields.domain("dns_query")
            + "!='' OR " + PriorityHuntObservationFields.domain("tls_server_name")
            + "!='' OR " + PriorityHuntObservationFields.domain("http_host") + "!='')");
      if (indicatorTypes.contains("sha256"))
        signals.put("SHA256", HASH + " AND " + PriorityHuntObservationFields.sha256() + "!=''");
      // Keep overall source liveness even when a Router reports only another type of observation.
      String coverageScope = switch (lane) {
        case IP -> AGENT + " OR " + ROUTER_FLOW;
        case ACTIVITY -> AGENT;
        case INDICATORS -> AGENT + " OR " + ROUTER_FLOW + " OR " + DOMAIN + " OR " + HASH;
      };
      String first = "";
      if (selected != null) {
        String focus = "concat(raw.source_type,':',raw.source_id)=" + sql.parameter(selected,"String");
        if (lane == Lane.ACTIVITY) coverageScope = "(" + coverageScope + ") AND " + focus;
        else first = "(" + focus + ") DESC,";
      }
      String summary = signals.entrySet().stream().map(e -> ",formatDateTime(maxOrNullIf(raw.observed_at,"
          + e.getValue() + ")," + UTC_FORMAT + ") AS " + e.getKey()).collect(Collectors.joining());
      var potential = new ArrayList<String>();
      if (lane == Lane.ACTIVITY) potential.add(AGENT + " AND " + ACTIVITY);
      if (lane == Lane.IP || indicatorTypes.contains("ip")) potential.add(ROUTER_FLOW + " OR " + PROCESS_NETWORK);
      if (indicatorTypes.contains("domain")) potential.add(DOMAIN);
      if (indicatorTypes.contains("sha256")) potential.add(HASH);
      String eligible = potential.isEmpty() ? "0" : String.join(" OR ",potential);
      String coverage = "SELECT raw.source_type AS source_type,raw.source_id AS source_id,"
          + "count() AS examined,countIf(" + eligible + ") AS potential,"
          + "countIf(" + FAILURE + ") AS failures,formatDateTime(max(raw.observed_at)," + UTC_FORMAT + ") AS last_at" + summary
          + " FROM " + table + " AS raw WHERE " + range + " AND raw.source_id!='' AND (" + coverageScope + ")"
          + " GROUP BY raw.source_type,raw.source_id ORDER BY " + first + "last_at DESC, source_id LIMIT " + (SENSOR_LIMIT + 1)
          + " BY source_type FORMAT JSONEachRow";
      var lastSeen = new HashMap<String,Instant>();
      var lastByType = new HashMap<String,Instant>();
      var lastSignal = new HashMap<String,Instant>();
      var sourceSignals = new HashMap<String,Map<String,Instant>>();
      long examined = 0;
      var candidates = new ArrayList<Source>();
      var counts = new HashMap<String,Integer>();
      boolean coverageTruncated = false;
      boolean smallBlocks = indicatorTypes.contains("domain") || indicatorTypes.contains("sha256");
      for (var row : readRows(coverage,"-coverage",smallBlocks)) {
        String type = (String) row.get("source_type");
        Instant at = Instant.parse((String) row.get("last_at"));
        lastByType.merge(type,at,PriorityHuntTelemetry::latest);
        String source = type + ":" + row.get("source_id");
        var observedSignals = new HashMap<String,Instant>();
        for (String key : signals.keySet()) {
          if (row.get(key) instanceof String seen) {
            Instant sample = Instant.parse(seen);
            lastSignal.merge(key, sample, PriorityHuntTelemetry::latest);
            observedSignals.put(key, sample);
          }
        }
        if (counts.merge(type,1,Integer::sum) > SENSOR_LIMIT) coverageTruncated = true;
        else {
          lastSeen.put(source, at);
          sourceSignals.put(source, Map.copyOf(observedSignals));
          examined += Long.parseLong(String.valueOf(row.getOrDefault("examined", 0)));
          long count = ((Number)row.get("potential")).longValue();
          if (count > 0 && (lane != Lane.ACTIVITY || ((Number)row.get("failures")).longValue() >= 5))
            candidates.add(new Source(source,count));
        }
      }
      var events = new EventReads(lane,predicate,indicatorTypes,smallBlocks);
      if (!predicate.isEmpty()) events.collect(candidates,selected);
      if (coverageTruncated && !predicate.isEmpty()) events.clipped.add("*");
      return new PriorityHunt.Telemetry(List.copyOf(events.rows),!events.clipped.isEmpty(),lastByType.get("SECURITY_ROUTER"),
          lastByType.get("AGENT"),Map.copyOf(lastSeen),coverageTruncated,Map.copyOf(lastSignal),examined,
          Map.copyOf(sourceSignals),Set.copyOf(events.clipped));
    }

    private final class EventReads {
      final Lane lane;
      final String predicate, projection;
      final boolean smallBlocks;
      final List<Map<String,Object>> rows = new ArrayList<>();
      final Set<String> clipped = new LinkedHashSet<>();
      final long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
      int reads;

      EventReads(Lane lane,String predicate,Set<String> types,boolean smallBlocks) {
        this.lane = lane;
        this.predicate = predicate;
        this.smallBlocks = smallBlocks;
        this.projection = PriorityHuntObservationFields.projection(physical,types,lane == Lane.ACTIVITY);
      }

      void collect(List<Source> candidates,String selected) {
        // A targeted IOC recheck still needs observations from other Router/Agent sources to verify attribution.
        if (selected != null) candidates.stream().filter(s -> s.key.equals(selected)).findFirst().ifPresent(focus -> {
          readBatch(List.of(focus));
          candidates.remove(focus);
        });
        // Rotate the starting source so a sustained budget limit does not always omit the same sensors.
        // Counts before deduplication/IOC matching let small sources share one bounded query.
        candidates.sort(Comparator.comparing(Source::key));
        if (!candidates.isEmpty()) Collections.rotate(candidates,-Math.floorMod(minute,candidates.size()));
        for (int start=0; start<candidates.size();) {
          int end = start + 1;
          long estimate = candidates.get(start).events;
          while (end<candidates.size() && end-start<SOURCES_PER_READ && estimate+candidates.get(end).events<=EVENT_LIMIT)
            estimate += candidates.get(end++).events;
          readBatch(candidates.subList(start,end));
          start = end;
        }
        rows.sort(Comparator.<Map<String,Object>,String>comparing(r -> (String)r.get("at")).reversed()
            .thenComparing(r -> (String)r.get("id")));
      }

      void readBatch(List<Source> batch) {
        if (reads >= MAX_EVENT_READS || rows.size() >= MAX_RETAINED_ROWS || System.nanoTime()-deadline>=0) {
          clip(batch);
          return;
        }
        reads++;
        List<Map<String,Object>> response;
        try { response = query(batch); }
        catch (IllegalStateException e) {
          if (Thread.currentThread().isInterrupted()) throw e;
          splitOrClip(batch);
          return;
        }
        // New rows may have arrived between coverage and the read. Never correlate a global partial page.
        if (response.size() >= EVENT_LIMIT+4) { splitOrClip(batch); return; }
        var bySource = new LinkedHashMap<String,List<Map<String,Object>>>();
        var familyCounts = new HashMap<List<String>,Integer>();
        int cap = lane == Lane.ACTIVITY ? ACTIVITY_FAMILY_LIMIT : EVENT_LIMIT;
        for (var row : response) {
          String key = row.get("source_type") + ":" + row.get("source_id");
          String kind = (String)row.get("event_type");
          String family = lane == Lane.ACTIVITY && kind.startsWith("process.") ? kind : "events";
          if (familyCounts.merge(List.of(key,family),1,Integer::sum) > cap) clipped.add(key);
          bySource.computeIfAbsent(key,ignored -> new ArrayList<>()).add(row);
        }
        bySource.forEach((key,sourceRows) -> {
          if (rows.size()+sourceRows.size() > MAX_RETAINED_ROWS) clipped.add(key);
          if (!clipped.contains(key)) rows.addAll(sourceRows);
        });
      }

      private List<Map<String,Object>> query(List<Source> batch) {
        var params = new LinkedHashMap<>(sql.statement("").parameters());
        var refs = new ArrayList<String>();
        for (var source : batch) {
          String name = "source" + refs.size();
          params.put(name,source.key);
          refs.add("{" + name + ":String}");
        }
        String scope = "concat(raw.source_type,':',raw.source_id) IN (" + String.join(",",refs) + ")";
        String filter = scope + " AND (" + predicate + ")";
        if (lane == Lane.ACTIVITY)
          filter += " AND (raw.asset_uid,raw.source_id) IN (SELECT raw.asset_uid,raw.source_id FROM " + table
              + " AS raw WHERE " + range + " AND " + AGENT + " AND " + scope + " AND " + FAILURE
              + " GROUP BY raw.asset_uid,raw.source_id HAVING count()>=5)";
        String query = "SELECT formatDateTime(raw.observed_at," + UTC_FORMAT + ") AS at," + id + " AS id,"
            + "raw.event_type AS event_type,raw.source_type AS source_type,raw.source_id AS source_id,"
            + "raw.asset_uid AS observed_asset_uid," + projection + " FROM " + table + " AS raw WHERE " + range
            + " AND " + filter + " ORDER BY raw.observed_at DESC,id," + stored + " DESC LIMIT 1 BY id";
        String cap = lane == Lane.ACTIVITY ? (ACTIVITY_FAMILY_LIMIT+1)
            + " BY source_type,source_id,if(event_type IN ('process.start','process.network'),event_type,'auth')"
            : (EVENT_LIMIT+1) + " BY source_type,source_id";
        var statement = new HuntSql.Statement("SELECT * FROM (" + query + ") ORDER BY at DESC,id LIMIT " + cap
            + " LIMIT " + (EVENT_LIMIT+4) + " FORMAT JSONEachRow",params);
        return smallBlocks ? storage.readSmallBlocks(statement,request+"-events") : storage.read(statement,request+"-events");
      }

      private void splitOrClip(List<Source> batch) {
        if (batch.size() == 1) { clip(batch); return; }
        int half = batch.size()/2;
        readBatch(batch.subList(0,half));
        readBatch(batch.subList(half,batch.size()));
      }

      private void clip(List<Source> batch) { batch.forEach(s -> clipped.add(s.key)); }
    }

    private List<Map<String,Object>> readRows(String query, String suffix, boolean smallBlocks) {
      var statement = sql.statement(query);
      String queryId = request + suffix;
      return smallBlocks ? storage.readSmallBlocks(statement,queryId) : storage.read(statement,queryId);
    }
  }

  private static Instant latest(Instant a, Instant b) { return a.isAfter(b) ? a : b; }
}
