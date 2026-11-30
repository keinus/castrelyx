package org.castrelyx.manager.hunt.v2;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import org.castrelyx.manager.hunt.v2.FirewallAccessDetector.Event;
import org.castrelyx.manager.hunt.v2.FirewallAccessDetector.Role;
import org.castrelyx.manager.hunt.v2.FirewallAccessDetector.Scope;

/** Reads typed observations from the canonical ingest table. No raw text is returned to the worker. */
final class FirewallHuntSql {
  static final int MAX_SCOPES = 64, BLOCK_LIMIT = 1024, FOLLOW_LIMIT = 256, SOURCE_LIMIT = 256;
  private static final String MESSAGE = "JSONExtractString(raw.event_json,'message')";
  private static final String ASUS = "raw.source_type='SYSLOG' AND raw.event_type='syslog.message'"
      + " AND JSONExtractString(raw.event_json,'provider')='asuswrt' AND JSONExtractString(raw.event_json,'program')='kernel'"
      + " AND JSONExtractString(raw.event_json,'transport') IN ('','udp') AND match("+MESSAGE+",'^DROP[[:space:]]')";
  private static final String VALID_DROP = ASUS+" AND "+token("PROTO")+"='TCP' AND "+port(token("DPT"))+">0"
      + " AND "+ip(token("SRC"))+"!='' AND "+ip(token("DST"))+"!=''";
  private static final String ROUTER = "raw.source_type='SECURITY_ROUTER' AND raw.event_type='zeek.conn'"
      + " AND JSONExtractString(raw.event_json,'log_family') IN ('','zeek')"
      + " AND JSONExtractString(raw.event_json,'raw','kind') IN ('','zeek.conn')"
      + " AND JSONExtractString(raw.event_json,'raw','source') IN ('','conn')";
  private static final String AGENT = "raw.source_type='AGENT' AND raw.event_type IN "
      + "('zeek.conn','suricata.drop','suricata.alert','process.network','auth.login.success')";
  private static final String ESTABLISHED = "('SF','S1','S2','S3','RSTO','RSTR')";
  private static final String FAILED_TCP = "('S0','REJ','RSTOS0','SH')";
  private static final String PROGRAM = "lower(JSONExtractString(raw.event_json,'program'))";
  private static final String PROVIDER = "lower(JSONExtractString(raw.event_json,'provider'))";
  private static final String CHANNEL = "lower(JSONExtractString(raw.event_json,'channel'))";
  private static final String EVENT_ID = "JSON_VALUE(raw.event_json,'$.event_id')";
  private static final String OUTCOME = "lower(JSONExtractString(raw.event_json,'outcome'))";
  private static final String SSH = "extractGroups("+MESSAGE+",'^Accepted (?:password|publickey|keyboard-interactive(?:/pam)?) for "
      +"[^[:space:]]+ from ([0-9A-Fa-f:.]+) port ([0-9]+) ssh2(?:[[:space:]:]|$)')";
  private static final String LOGIN = "raw.event_type='auth.login.success'";
  private static final String REMOTE_IP = "if("+LOGIN+" AND "+PROGRAM+"='sshd',arrayElement("+SSH+",1),"
      +field("src_ip","SourceIp","IpAddress","id.orig_h")+")";
  private static final String REMOTE_PORT = "if("+LOGIN+" AND "+PROGRAM+"='sshd',arrayElement("+SSH+",2),"
      +field("src_port","SourcePort","IpPort","id.orig_p")+")";
  private static final String LOCAL_IP = field("dest_ip","dst_ip","DestinationIp","id.resp_h");
  private static final String LOCAL_PORT = field("dest_port","dst_port","DestinationPort","id.resp_p");
  private static final String TCP = "lower("+field("proto","protocol","Protocol")+")='tcp'";
  private static final String NATIVE_LOGIN = LOGIN+" AND ("+PROGRAM+"='sshd' AND length("+SSH+")=2 AND "
      +OUTCOME+"='success' OR "+EVENT_ID+"='4624' AND "+PROVIDER+"='microsoft-windows-security-auditing'"
      +" AND "+CHANNEL+"='security' AND "+field("LogonType")+" IN ('3','10')"
      +" AND lower("+field("audit_success")+") NOT IN ('false','0') AND "+OUTCOME+" IN ('','success','unknown'))";
  private static final String INBOUND = "raw.event_type='process.network' AND "+TCP
      +" AND lower("+field("Initiated","initiated")+") IN ('false','0')"
      +" AND "+OUTCOME+" NOT IN ('failure','failed','denied','blocked','rejected')"
      +" AND (upper("+field("connection_state")+") IN ('CONNECTED','ESTABLISHED') OR ("
      +PROVIDER+"='microsoft-windows-sysmon' AND "+EVENT_ID+"='3' AND "+field("connection_state")+"=''))";
  private final HuntStorage storage;
  private final String table, id, stored;
  private final String request = "hunt-"+UUID.randomUUID();
  private final Instant asOf;

  FirewallHuntSql(HuntStorage storage,Instant asOf) {
    this.storage = storage;
    this.asOf = asOf;
    table = HuntReadModel.table(storage.database());
    boolean physical = storage.materialized();
    id = physical ? "raw.hunt2_id" : HuntReadModel.identity("raw");
    stored = physical ? "raw.hunt2_stored_at" : HuntReadModel.STORED_AT;
  }

  private static String time(Instant at) { return "fromUnixTimestamp64Milli("+at.toEpochMilli()+")"; }

  private String range(Instant from,Instant until) {
    return " FROM "+table+" AS raw WHERE raw.source_id!='' AND raw.observed_at >= "+time(from)
        +" AND raw.observed_at < "+time(until)+" AND raw.observed_at <= "+time(asOf)+" AND "+stored+" <= "+time(asOf);
  }

  private List<Map<String,Object>> read(String query,HuntSql parameters,String name) {
    return storage.readSmallBlocks(parameters.statement(query+" FORMAT JSONEachRow"),request+"-"+name);
  }

  private static String token(String key) {
    return "extract("+MESSAGE+",'(?:^|[[:space:]])"+key+"=([^[:space:]]+)(?:[[:space:]]|$)')";
  }

  private static String ip(String field) {
    // ClickHouse maps numeric IPv4 to ::ffff:x.x.x.x; keep the canonical user-visible address.
    return "ifNull(replaceRegexpOne(toString(toIPv6OrNull("+field+")),'^::ffff:',''),'')";
  }

  private static String port(String field) { return "ifNull(accurateCastOrNull(toInt64OrNull("+field+"),'UInt16'),0)"; }

  private static String field(String... names) {
    var paths = new ArrayList<String>();
    for (String scope : List.of("", "fields.")) for (String name : names)
      paths.add("nullIf(JSON_VALUE(raw.event_json,'$."+scope+"\""+name+"\"'),'')");
    return "coalesce("+String.join(",",paths)+",'')";
  }

  record Coverage(Map<String,Instant> sources, Instant lastDrop, long scanned, boolean limited) {}

  record SourceFilter(String route, String sensor) {
    static SourceFilter of(String source) {
      if (source == null) return new SourceFilter("", "");
      int separator = source.indexOf(':');
      String prefix = separator < 0 ? "" : source.substring(0,separator);
      String route = switch (prefix) {
        case "SYSLOG", "SECURITY_ROUTER" -> prefix;
        case "AGENT", "AGENT_AUTH", "AGENT_INBOUND" -> "AGENT";
        default -> "";
      };
      // An unprefixed transport sender can itself be an IPv6 literal.
      String sensor = route.isEmpty() ? source : source.substring(separator+1);
      if (sensor.isBlank()) throw new IllegalArgumentException("재검사할 수집원 ID가 필요합니다.");
      return new SourceFilter(route.isEmpty() ? "SYSLOG" : route, sensor);
    }

    String restrictDrops(HuntSql parameters) {
      return route.equals("SYSLOG") ? " AND raw.source_id=" + bind(parameters,sensor) : "";
    }

    String coverageOrder(HuntSql parameters) {
      if (route.isEmpty() || route.equals("SYSLOG")) return "";
      // Keep the selected authenticated input visible even beyond the source listing limit.
      // Its signal-specific timestamp still comes exclusively from matching native records.
      return "(route=" + bind(parameters,route) + " AND sensor=" + bind(parameters,sensor) + ") DESC,";
    }
  }

  Coverage coverage(Instant from,Instant until,SourceFilter selected) {
    var params = new HuntSql(storage.database());
    var rows = read("""
        SELECT route,sensor,toUnixTimestamp64Milli(last_seen) AS last_ms,
          toUnixTimestamp64Milli(auth_seen) AS auth_ms,toUnixTimestamp64Milli(inbound_seen) AS inbound_ms,
          sum(observations) OVER (PARTITION BY route) AS total,
          toUnixTimestamp64Milli(max(last_seen) OVER (PARTITION BY route)) AS latest_ms
        FROM (SELECT raw.source_type AS route,raw.source_id AS sensor,count() AS observations,max(raw.observed_at) AS last_seen,
          maxOrNullIf(raw.observed_at,route='AGENT' AND %s AND %s!='' AND %s>0) AS auth_seen,
          maxOrNullIf(raw.observed_at,route='AGENT' AND %s AND %s!='' AND %s>0 AND %s!='' AND %s>0) AS inbound_seen
          %s AND ((%s) OR (%s) OR (%s)) GROUP BY route,sensor)
        ORDER BY route,%s last_seen DESC,sensor LIMIT %d BY route
        """.formatted(NATIVE_LOGIN,ip(REMOTE_IP),port(REMOTE_PORT),INBOUND,ip(REMOTE_IP),port(REMOTE_PORT),
            ip(LOCAL_IP),port(LOCAL_PORT),range(from,until),ASUS+selected.restrictDrops(params),ROUTER,AGENT,
            selected.coverageOrder(params),SOURCE_LIMIT+1),params,"coverage");
    var sources = new LinkedHashMap<String,Instant>();
    var counts = new HashMap<String,Integer>();
    Instant last = null;
    long scanned = 0;
    boolean limited = false;
    for (var row : rows) {
      String route = str(row,"route");
      if (counts.merge(route,1,Integer::sum)>SOURCE_LIMIT) {
        // A targeted query selects its SYSLOG inputs before grouping, or sorts the chosen
        // authenticated observer first. Other source names omitted from this status list
        // do not truncate the actual packet / authentication reads below.
        if (selected.route().isEmpty()) limited = true;
        continue;
      }
      String sensor = str(row,"sensor");
      sources.put(route+":"+sensor,ms(row,"last_ms"));
      if (row.get("auth_ms") != null) sources.put("AGENT_AUTH:"+sensor,ms(row,"auth_ms"));
      if (row.get("inbound_ms") != null) sources.put("AGENT_INBOUND:"+sensor,ms(row,"inbound_ms"));
      if (route.equals("SYSLOG")) { last=ms(row,"latest_ms"); scanned=number(row,"total"); }
    }
    return new Coverage(Map.copyOf(sources),last,scanned,limited);
  }

  List<Scope> scopes(Instant from,Instant until,SourceFilter selected) {
    // A pair that cannot have ten distinct ports over the entire bounded period cannot fire
    // in a sliding five-minute subset. Only qualifying pairs are read back as individual packets.
    var params = new HuntSql(storage.database());
    String sql = "SELECT raw.source_id AS sensor,"+ip(token("SRC"))+" AS src,"+ip(token("DST"))+" AS dst"
        +range(from.minusSeconds(FirewallAccessDetector.BURST_SECONDS),until)+" AND "+VALID_DROP
        +selected.restrictDrops(params)
        +" GROUP BY sensor,src,dst HAVING uniqUpTo(9)("+port(token("DPT"))+") >= 10 AND max(raw.observed_at)>="+time(from)
        +" ORDER BY sensor,src,dst LIMIT "+(MAX_SCOPES+1);
    return read(sql,params,"groups").stream()
        .map(r -> new Scope(str(r,"sensor"),str(r,"src"),str(r,"dst"))).toList();
  }

  List<Event> blocks(List<Scope> batch,Instant from,Instant until) {
    var params = new HuntSql(storage.database());
    String groups = batch.stream().map(p -> "("+bind(params,p.sensor())+","+bind(params,p.src())+","+bind(params,p.dst())+")")
        .collect(Collectors.joining(","));
    // The original yearless device stamp and datagram survive UDP retransmission with a new receipt time.
    String nativePacket = "if(JSONExtractString(raw.event_json,'device_timestamp')!='' AND JSONExtractString(raw.event_json,'raw')!='',"
        +"lower(hex(SHA256(concat(JSONExtractString(raw.event_json,'device_timestamp'),'\\0',JSONExtractString(raw.event_json,'raw'))))),"+id+")";
    String sql = projection("'BLOCK'",ip(token("SRC")),ip(token("DST")),port(token("SPT")),port(token("DPT")),nativePacket,"false")
        +range(from,until)+" AND "+VALID_DROP+" AND (sensor,src,dst) IN ("+groups+")"
        +" ORDER BY sensor,src,dst,at_ms,proof LIMIT "+(BLOCK_LIMIT+1)+" BY sensor,src,dst";
    return events(read(sql,params,"blocks"));
  }

  List<Event> follow(List<Scope> batch,Instant from,Instant until) {
    var params = new HuntSql(storage.database());
    var tuples = new LinkedHashSet<String>();
    var sources = new LinkedHashSet<String>();
    for (var p : batch) {
      String src = bind(params,p.src());
      sources.add(src);
      tuples.add("("+src+","+bind(params,p.dst())+")");
    }
    // A host login may omit its local socket. Include competing inbound sockets from this
    // remote address, even on another interface/service of the same receiving Agent.
    String remoteOnly = "role IN ('LOGIN','HOST')";
    String sql = "SELECT * FROM ("+router(from,until)+" UNION ALL "+agent(from,until)+") WHERE role!=''"
        +" AND src!='' AND sport>0 AND (role='LOGIN' OR (dst!='' AND dport>0))"
        +" AND (("+remoteOnly+" AND src IN ("+String.join(",",sources)+")) OR"
        +" (NOT ("+remoteOnly+") AND (src,dst) IN ("+String.join(",",tuples)+")))"
        +" ORDER BY src,if("+remoteOnly+",'',dst),role,at_ms,route,sensor,proof LIMIT "+(FOLLOW_LIMIT+1)
        +" BY src,if("+remoteOnly+",'',dst),role";
    return events(read(sql,params,"follow"));
  }

  private String router(Instant from,Instant until) {
    String state = raw("conn_state");
    String role = "multiIf("+state+" IN "+ESTABLISHED+",'CONNECTION',"+state+" IN "+FAILED_TCP+",'PROBE','')";
    String sql = projection(role,ip(raw("id.orig_h")),ip(raw("id.resp_h")),port(raw("id.orig_p")),
        port(raw("id.resp_p")),raw("uid"),nat());
    return sql+range(from,until)+" AND "+ROUTER+" AND "+raw("uid")+"!='' AND lower("+raw("proto")+")='tcp'";
  }

  private static String raw(String key) { return "JSON_VALUE(raw.event_json,'$.raw.data.\""+key+"\"')"; }

  private static String nat() {
    var conditions = List.of(
        "lower("+mappingField("nat")+") NOT IN ('','none','no','false','0')",
        changedAddress("originalDestinationIp","dst"),changedAddress("translated_dst_ip","dst"),
        changedAddress("originalSourceIp","src"),changedAddress("translated_src_ip","src"),
        changedPort("originalDestinationPort","dport"),changedPort("translated_dst_port","dport"),
        changedPort("originalSourcePort","sport"),changedPort("translated_src_port","sport"));
    return "("+String.join(" OR ",conditions)+")";
  }

  private static String mappingField(String key) {
    return "coalesce(nullIf("+raw(key)+",''),JSON_VALUE(raw.event_json,'$."+key+"'))";
  }

  private static String changedAddress(String key,String observed) {
    String address = mappingField(key);
    return "("+address+"!='' AND "+ip(address)+"!="+observed+")";
  }

  private static String changedPort(String key,String observed) {
    String value = port(mappingField(key));
    return "("+value+">0 AND "+value+"!="+observed+")";
  }

  private String agent(Instant from,Instant until) {
    String zeek = "raw.event_type='zeek.conn'";
    String suricata = "raw.event_type IN ('suricata.drop','suricata.alert') AND "+PROVIDER+"='suricata'"
        +" AND (raw.event_type='suricata.drop' OR lower(JSON_VALUE(raw.event_json,'$.data.alert.action'))='blocked'"
        +" OR lower(JSON_VALUE(raw.event_json,'$.data.verdict.action'))='drop')";
    String state = "upper("+field("conn_state","connection_state")+")";
    String nativeZeek = zeek+" AND "+PROVIDER+"='zeek' AND "+field("uid")+"!=''";
    String role = "multiIf("+NATIVE_LOGIN+",'LOGIN',"+suricata+",'PROBE',"+INBOUND+",'HOST',"
        +nativeZeek+" AND "+state+" IN "+ESTABLISHED+",'CONNECTION',"
        +nativeZeek+" AND "+state+" IN "+FAILED_TCP+",'PROBE','')";
    String wire = "multiIf("+zeek+","+field("uid")+",startsWith(raw.event_type,'suricata.'),"+field("flow_id")+",'')";
    return projection(role,ip(REMOTE_IP),ip(LOCAL_IP),port(REMOTE_PORT),port(LOCAL_PORT),wire,nat())
        +range(from,until)+" AND "+AGENT+" AND ("+LOGIN+" OR "+TCP+")";
  }

  private String projection(String role,String src,String dst,String sport,String dport,String wire,String nat) {
    return "SELECT "+id+" AS proof,toUnixTimestamp64Milli(raw.observed_at) AS at_ms,raw.source_type AS route,"
        +"raw.source_id AS sensor,raw.event_type AS native_kind,raw.asset_uid AS asset,"+role+" AS role,"
        +src+" AS src,"+dst+" AS dst,"+sport+" AS sport,"+dport+" AS dport,"+wire+" AS wire,"+nat+" AS nat_seen";
  }

  PriorityHuntTelemetry.LateWindow late(Instant receivedAfter,Instant floor,Instant until) {
    var params = new HuntSql(storage.database());
    // Old event-time partitions can receive new records. Select recently written/merged parts
    // first; a merge may cause an extra read, but stored_at still decides receipt eligibility.
    String recentParts = "SELECT name FROM system.parts WHERE database="+bind(params,storage.database())
        +" AND table='manager_events' AND modification_time >= "+time(receivedAfter.minus(Duration.ofMinutes(2)));
    var row = read("SELECT toUnixTimestamp64Milli(minOrNull(raw.observed_at)) AS first_ms,"
        +"toUnixTimestamp64Milli(maxOrNull(raw.observed_at)) AS last_ms"+range(floor,until)
        +" AND raw._part IN ("+recentParts+") AND "+stored+">"+time(receivedAfter)
        +" AND (("+VALID_DROP+") OR ("+ROUTER+") OR ("+AGENT+"))",params,"late").getFirst();
    return row.get("first_ms")==null ? null : new PriorityHuntTelemetry.LateWindow(ms(row,"first_ms"),ms(row,"last_ms"));
  }

  private static List<Event> events(List<Map<String,Object>> rows) {
    return rows.stream().map(r -> new Event(str(r,"proof"),ms(r,"at_ms"),str(r,"route"),str(r,"sensor"),
        str(r,"native_kind"),Role.valueOf(str(r,"role")),str(r,"src"),str(r,"dst"),
        (int)number(r,"sport"),(int)number(r,"dport"),str(r,"wire"),str(r,"asset"),
        Objects.equals(r.get("nat_seen"),true) || Objects.equals(r.get("nat_seen"),1))).toList();
  }

  private static String bind(HuntSql sql,String value) { return sql.parameter(value,"String"); }
  private static String str(Map<String,Object> row,String key) { return Objects.toString(row.get(key),""); }
  private static long number(Map<String,Object> row,String key) { return ((Number)row.get(key)).longValue(); }
  private static Instant ms(Map<String,Object> row,String key) { return Instant.ofEpochMilli(number(row,key)); }
}
