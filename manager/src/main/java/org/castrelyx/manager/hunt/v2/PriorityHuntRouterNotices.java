package org.castrelyx.manager.hunt.v2;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Evidence;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Match;
import org.springframework.stereotype.Component;

/** Resolves authenticated Zeek notice ancestry using the producer's native, sensor-local connection UID. */
@Component
public class PriorityHuntRouterNotices {
  private static final List<String> SENSOR_NOTICES = List.of(
      "CaptureLoss::Too_Little_Traffic", "CaptureLoss::Too_Much_Loss", "PacketFilter::Dropped_Packets");
  static boolean sensorNotice(String name) { return SENSOR_NOTICES.contains(name); }
  static String sensorNoticeSql(String name) {
    return "(" + name + " IN ('" + String.join("','", SENSOR_NOTICES) + "'))";
  }
  private static final Duration SPAN = Duration.ofMinutes(30);
  private static final int MAX_REFERENCES = 256;
  public static final String LIMITED = "Router 경보 원본 대조는 실행 구간별 대표 연결 256개까지 확인했습니다.";
  private final HuntStorage storage;

  public PriorityHuntRouterNotices(HuntStorage storage) {
    this.storage = storage;
  }

  private record Wire(String sensor, String id, Instant at) {}
  private record Connection(String sensor, String uid) {}
  private record Notice(String id, Instant at) {}

  public List<Match> enrich(List<Match> matches, List<Map<String,Object>> sourceRows, Instant asOf) {
    var nativeIds = new HashMap<Wire,Connection>();
    for (var row : sourceRows) {
      if (!"SECURITY_ROUTER".equals(row.get("source_type")) || !"zeek.conn".equals(row.get("event_type"))
          || !(row.get("connection_uid") instanceof String uid) || !uid.matches("[A-Za-z0-9_.:-]{1,160}")
          || !(row.get("source_id") instanceof String sensor) || sensor.isBlank()
          || !(row.get("id") instanceof String id) || id.isBlank()) continue;
      var wire = new Wire(sensor, id, Instant.parse(String.valueOf(row.get("at"))));
      nativeIds.put(wire, new Connection(sensor, uid));
    }
    var requested = new LinkedHashMap<Connection,Instant>();
    boolean limited = false;
    for (Match match : matches) for (Evidence item : match.evidence()) {
      if (!wireEvidence(item) || item.at().isAfter(asOf)) continue;
      Connection key = nativeIds.get(new Wire(item.source(),item.id(),item.at()));
      if (key == null || requested.containsKey(key)) continue;
      if (requested.size() < MAX_REFERENCES) requested.put(key, item.at());
      else limited = true;
    }
    if (requested.isEmpty()) return matches;
    var notices = new HashMap<Wire,Notice>();
    var refs = new ArrayList<>(requested.entrySet());
    for (int offset = 0; offset < refs.size(); offset += 32) {
      var batch = refs.subList(offset, Math.min(refs.size(),offset + 32));
      load(batch, asOf, notices);
    }
    var result = new ArrayList<Match>();
    for (Match match : matches) {
      var evidence = new ArrayList<>(match.evidence());
      var origins = new HashSet<String>();
      for (Evidence item : evidence) if ("DERIVED".equals(item.relation())) origins.add(item.originId());
      for (Evidence item : match.evidence()) {
        if (!wireEvidence(item)) continue;
        var notice = notices.get(new Wire(item.source(),item.id(),item.at()));
        if (notice != null && origins.add(item.originId()))
          evidence.add(new Evidence(notice.id(),item.source(),"zeek.notice",notice.at(),
              "같은 Router 연결 UID에서 파생된 Zeek 경보", "DERIVED", item.originId()));
      }
      var gaps = new ArrayList<>(match.gaps());
      if (limited && !gaps.contains(LIMITED)) gaps.add(LIMITED);
      result.add(match.withEvidence(evidence,gaps));
    }
    return List.copyOf(result);
  }

  private static boolean wireEvidence(Evidence item) {
    return "DIRECT".equals(item.relation()) && "zeek.conn".equals(item.kind());
  }

  private void load(List<Map.Entry<Connection,Instant>> refs, Instant asOf, Map<Wire,Notice> notices) {
    var sql = new HuntSql(storage.database());
    boolean physical = storage.materialized();
    String id = physical ? "raw.hunt2_id" : HuntReadModel.identity("raw");
    String stored = physical ? "raw.hunt2_stored_at" : HuntReadModel.STORED_AT;
    var predicates = new ArrayList<String>();
    for (var ref : refs) {
      predicates.add("(raw.source_id=" + sql.parameter(ref.getKey().sensor(),"String") + " AND native_uid="
          + sql.parameter(ref.getKey().uid(),"String") + " AND raw.observed_at BETWEEN "
          + time(sql,ref.getValue().minus(SPAN)) + " AND " + time(sql,ref.getValue().plus(SPAN)) + ")");
    }
    String query = """
        WITH coalesce(nullIf(JSON_VALUE(raw.event_json,'$.raw.data.uid'),''),
                      nullIf(JSON_VALUE(raw.event_json,'$.raw.data.conn.uid'),''),'') AS native_uid,
             %s AS proof_id
        SELECT raw.source_id AS sensor, native_uid,
               uniqExactIf(tuple(proof_id,raw.observed_at),raw.event_type='zeek.conn') AS parent_count,
               minIf(proof_id,raw.event_type='zeek.conn') AS parent_id,
               formatDateTime(minIf(raw.observed_at,raw.event_type='zeek.conn'),'%%Y-%%m-%%dT%%H:%%i:%%S.%%fZ','UTC') AS parent_at,
               argMinIf(proof_id,tuple(raw.observed_at,proof_id),raw.event_type='zeek.notice') AS notice_id,
               formatDateTime(minIf(raw.observed_at,raw.event_type='zeek.notice'),'%%Y-%%m-%%dT%%H:%%i:%%S.%%fZ','UTC') AS notice_at
        FROM %s AS raw WHERE raw.source_type='SECURITY_ROUTER' AND raw.event_type IN ('zeek.conn','zeek.notice')
          AND (raw.event_type='zeek.conn' OR NOT %s)
          AND raw.observed_at<=%s AND %s<=%s AND (%s)
        GROUP BY raw.source_id,native_uid HAVING parent_count=1 AND countIf(raw.event_type='zeek.notice')>0
        LIMIT %d FORMAT JSONEachRow
        """.formatted(id,HuntReadModel.table(storage.database()),sensorNoticeSql("JSONExtractString(raw.event_json,'raw','data','note')"),
            time(sql,asOf),stored,time(sql,asOf),
            String.join(" OR ",predicates),refs.size());
    var scopes = new HashSet<Connection>();
    refs.forEach(entry -> scopes.add(entry.getKey()));
    for (var row : storage.read(sql.statement(query),"hunt-" + UUID.randomUUID() + "-notices")) {
      var key = new Connection(String.valueOf(row.get("sensor")),String.valueOf(row.get("native_uid")));
      if (!scopes.contains(key) || !"1".equals(String.valueOf(row.get("parent_count")))) continue;
      Instant parent = Instant.parse(String.valueOf(row.get("parent_at"))),
          observed = Instant.parse(String.valueOf(row.get("notice_at")));
      if (parent.isAfter(asOf) || observed.isAfter(asOf) || Duration.between(parent,observed).abs().compareTo(SPAN)>0) continue;
      notices.put(new Wire(key.sensor(),String.valueOf(row.get("parent_id")),parent),
          new Notice(String.valueOf(row.get("notice_id")),observed));
    }
  }

  private static String time(HuntSql sql, Instant value) {
    return "fromUnixTimestamp64Milli(" + sql.parameter(Long.toString(value.toEpochMilli()), "Int64") + ")";
  }
}
