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
  private final HuntStorage storage;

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
    return window.read(Lane.IP, ipPredicate(window.sql, values), Set.of());
  }

  public PriorityHunt.Telemetry readIndicators(Instant from, Instant until, Instant asOf, List<PriorityHunt.Indicator> indicators) {
    validateWindow(from, until, asOf);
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
    return window.read(Lane.INDICATORS, String.join(" OR ",predicates.values()), predicates.keySet());
  }

  public PriorityHunt.Telemetry readActivity(Instant from, Instant until, Instant asOf) {
    validateWindow(from, until, asOf);
    var window = new Window(from, until, asOf);
    // Positive anchor events precede bounded reads of high-volume Sysmon traffic.
    // The same host can have multiple collectors; keep their input streams independent.
    String anchors = "SELECT raw.asset_uid,raw.source_id FROM " + window.table + " AS raw WHERE "
        + window.range + " AND " + AGENT + " AND " + LOGINS + " GROUP BY raw.asset_uid,raw.source_id"
        + " HAVING countIf(" + FAILURE + ")>0 AND countIf(raw.event_type='auth.login.success')>0";
    String candidates = AGENT + " AND " + ACTIVITY + " AND (raw.asset_uid,raw.source_id) IN (" + anchors + ")";
    return window.read(Lane.ACTIVITY, candidates, Set.of());
  }

  /** Inclusive event-time extrema for retained Agent records that arrived after a prior scan. */
  public record LateWindow(Instant first, Instant last) {}

  public LateWindow lateActivity(Instant receivedAfter, Instant asOf, Instant liveFrom) {
    if (receivedAfter == null || asOf == null || liveFrom == null || liveFrom.isAfter(asOf))
      throw new IllegalArgumentException("잘못된 지연 수집 조회 구간입니다.");
    Instant floor = asOf.minus(Duration.ofDays(30));
    if (!receivedAfter.isBefore(asOf) || !floor.isBefore(liveFrom)) return null;
    var window = new Window(floor,liveFrom,asOf);
    String query = "SELECT formatDateTime(minOrNull(raw.observed_at)," + UTC_FORMAT + ") AS first_at,"
        + "formatDateTime(maxOrNull(raw.observed_at)," + UTC_FORMAT + ") AS last_at FROM " + window.table
        + " AS raw WHERE " + window.range + " AND " + AGENT + " AND raw.source_id!='' AND " + ACTIVITY
        + " AND " + window.stored + " > " + window.time(receivedAfter) + " FORMAT JSONEachRow";
    var row = storage.read(window.sql.statement(query),window.request + "-late").getFirst();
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
    Window(Instant from, Instant until, Instant asOf) {
      String cutoff = time(asOf);
      range = "raw.observed_at >= " + time(from) + " AND raw.observed_at < " + time(until)
          + " AND raw.observed_at <= " + cutoff + " AND " + stored + " <= " + cutoff;
    }

    String time(Instant instant) {
      return "parseDateTime64BestEffort(" + sql.parameter(instant.toString(),"String") + ",3,'UTC')";
    }

    PriorityHunt.Telemetry read(Lane lane, String predicate, Set<String> indicatorTypes) {
      var signals = new LinkedHashMap<String,String>();
      if (lane != Lane.INDICATORS) {
        signals.put("AUTH", AGENT + " AND " + LOGINS);
        signals.put("PROCESS_NETWORK", PROCESS_NETWORK);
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
      String summary = signals.entrySet().stream().map(e -> ",formatDateTime(maxOrNullIf(raw.observed_at,"
          + e.getValue() + ")," + UTC_FORMAT + ") AS " + e.getKey()).collect(Collectors.joining());
      String coverage = "SELECT raw.source_type AS source_type,raw.source_id AS source_id,"
          + "formatDateTime(max(raw.observed_at)," + UTC_FORMAT + ") AS last_at" + summary
          + " FROM " + table + " AS raw WHERE " + range + " AND raw.source_id!='' AND (" + coverageScope + ")"
          + " GROUP BY raw.source_type,raw.source_id ORDER BY last_at DESC, source_id LIMIT " + (SENSOR_LIMIT + 1)
          + " BY source_type FORMAT JSONEachRow";
      var lastSeen = new HashMap<String,Instant>();
      var lastByType = new HashMap<String,Instant>();
      var lastSignal = new HashMap<String,Instant>();
      var counts = new HashMap<String,Integer>();
      boolean coverageTruncated = false;
      boolean smallBlocks = indicatorTypes.contains("domain") || indicatorTypes.contains("sha256");
      for (var row : readRows(coverage,"-coverage",smallBlocks)) {
        String type = (String) row.get("source_type");
        Instant at = Instant.parse((String) row.get("last_at"));
        lastByType.merge(type,at,PriorityHuntTelemetry::latest);
        if (counts.merge(type,1,Integer::sum) > SENSOR_LIMIT) coverageTruncated = true;
        else lastSeen.put(type + ":" + row.get("source_id"),at);
        for (String key : signals.keySet())
          if (row.get(key) instanceof String seen) lastSignal.merge(key,Instant.parse(seen),PriorityHuntTelemetry::latest);
      }
      var rows = new ArrayList<Map<String,Object>>();
      boolean truncated = false;
      if (!predicate.isEmpty()) {
        String query = "SELECT formatDateTime(raw.observed_at," + UTC_FORMAT + ") AS at," + id + " AS id,"
            + "raw.event_type AS event_type,raw.source_type AS source_type,raw.source_id AS source_id,"
            + "raw.asset_uid AS observed_asset_uid," + PriorityHuntObservationFields.projection(physical,
                indicatorTypes,lane == Lane.ACTIVITY)
            + " FROM " + table + " AS raw WHERE " + range + " AND raw.source_id!='' AND (" + predicate + ")"
            + " ORDER BY raw.observed_at DESC,id," + stored + " DESC LIMIT 1 BY id";
        if (lane == Lane.ACTIVITY)
          query = "SELECT * FROM (" + query + ") ORDER BY at DESC,id LIMIT " + (ACTIVITY_FAMILY_LIMIT + 1)
              + " BY if(event_type IN ('process.start','process.network'),event_type,'auth')";
        else query += " LIMIT " + (EVENT_LIMIT + 1);
        var familyCounts = new HashMap<String,Integer>();
        for (var row : readRows(query + " FORMAT JSONEachRow","-events",smallBlocks)) {
          String type = (String) row.get("event_type");
          String family = lane == Lane.ACTIVITY && type.startsWith("process.") ? type : "events";
          if (familyCounts.merge(family,1,Integer::sum) > (lane == Lane.ACTIVITY ? ACTIVITY_FAMILY_LIMIT : EVENT_LIMIT))
            truncated = true;
          else rows.add(row);
        }
      }
      return new PriorityHunt.Telemetry(List.copyOf(rows),truncated,lastByType.get("SECURITY_ROUTER"),
          lastByType.get("AGENT"),Map.copyOf(lastSeen),coverageTruncated,Map.copyOf(lastSignal));
    }

    private List<Map<String,Object>> readRows(String query, String suffix, boolean smallBlocks) {
      var statement = sql.statement(query);
      String queryId = request + suffix;
      return smallBlocks ? storage.readSmallBlocks(statement,queryId) : storage.read(statement,queryId);
    }
  }

  private static Instant latest(Instant a, Instant b) { return a.isAfter(b) ? a : b; }
}
