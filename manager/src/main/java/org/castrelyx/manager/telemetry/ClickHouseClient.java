package org.castrelyx.manager.telemetry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLEncoder;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.castrelyx.manager.config.ManagerProperties;
import org.castrelyx.manager.asset.AssetService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Component
public class ClickHouseClient {
  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
  private static final DateTimeFormatter CLICKHOUSE_DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss[.SSS][.SS][.S]");
  private static final DateTimeFormatter CLICKHOUSE_DATE_TIME_OUT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
      .withZone(ZoneOffset.UTC);
  private static final String RECENT_TRANSFORMED_DASHBOARD_FILTER = "AND observed_at >= now() - INTERVAL 1 HOUR";
  private static final String STATE_DASHBOARD_FILTER = "AND observed_at >= now() - INTERVAL 30 DAY";
  private static final List<String> DASHBOARD_STATE_TYPES = List.of(
      "socket", "service", "firewall", "interface", "process", "package");

  private final AssetService assetService;
  private final ManagerProperties properties;
  private final RestClient restClient;

  public ClickHouseClient(ManagerProperties properties, RestClient.Builder builder) {
    this(properties, builder, null);
  }

  @Autowired
  public ClickHouseClient(ManagerProperties properties, RestClient.Builder builder,
      AssetService assetService) {
    this.assetService = assetService;
    this.properties = properties;
    this.restClient = builder.build();
  }

  private String queryTable(String tableName) {
    String table = tableReference(properties.clickhouse().database(), tableName);
    Map<String, String> aliases = assetService == null ? Map.of() : assetService.telemetryAliases();
    if (aliases.isEmpty()) return table;
    List<String> keys = aliases.keySet().stream().sorted().toList();
    String from = keys.stream().map(ClickHouseClient::sqlString).collect(java.util.stream.Collectors.joining(", "));
    String to = keys.stream().map(key -> sqlString(aliases.get(key))).collect(java.util.stream.Collectors.joining(", "));
    return "(SELECT * REPLACE (transform(asset_uid, [" + from + "], [" + to + "], asset_uid) AS asset_uid) FROM " + table + ")";
  }

  public void execute(String sql) {
    post(sql, "").toBodilessEntity();
  }

  public void ensureCanonicalTables() {
    String database = properties.clickhouse().database();
    execute(CanonicalTelemetrySchema.createMetricSamples(database));
    execute(CanonicalTelemetrySchema.createStateSnapshots(database));
    execute(CanonicalTelemetrySchema.createEvents(database));
    ensureCanonicalRetentionAndIndexes(database);
  }

  private void ensureCanonicalRetentionAndIndexes(String database) {
    String metricTable = tableReference(database, "manager_metric_samples");
    String stateTable = tableReference(database, "manager_state_snapshots");
    String eventTable = tableReference(database, "manager_events");
    execute("ALTER TABLE " + metricTable
        + " MODIFY TTL toDateTime(observed_at) + INTERVAL 30 DAY DELETE SETTINGS materialize_ttl_after_modify=0");
    execute("ALTER TABLE " + stateTable
        + " MODIFY TTL toDateTime(observed_at) + INTERVAL 30 DAY DELETE SETTINGS materialize_ttl_after_modify=0");
    execute("ALTER TABLE " + eventTable
        + " MODIFY TTL toDateTime(observed_at) + INTERVAL 30 DAY DELETE SETTINGS materialize_ttl_after_modify=0");
    execute("ALTER TABLE " + metricTable + " ADD INDEX IF NOT EXISTS idx_metric_observed_at observed_at TYPE minmax GRANULARITY 1");
    execute("ALTER TABLE " + metricTable + " ADD INDEX IF NOT EXISTS idx_metric_name metric_name TYPE set(4096) GRANULARITY 4");
    execute("ALTER TABLE " + metricTable + " ADD INDEX IF NOT EXISTS idx_metric_asset asset_uid TYPE bloom_filter(0.01) GRANULARITY 4");
    execute("ALTER TABLE " + stateTable + " ADD INDEX IF NOT EXISTS idx_state_observed_at observed_at TYPE minmax GRANULARITY 1");
    execute("ALTER TABLE " + stateTable + " ADD INDEX IF NOT EXISTS idx_state_type state_type TYPE set(1024) GRANULARITY 4");
    execute("ALTER TABLE " + stateTable + " ADD INDEX IF NOT EXISTS idx_state_asset asset_uid TYPE bloom_filter(0.01) GRANULARITY 4");
    execute("ALTER TABLE " + eventTable + " ADD INDEX IF NOT EXISTS idx_event_observed_at observed_at TYPE minmax GRANULARITY 1");
    execute("ALTER TABLE " + eventTable + " ADD INDEX IF NOT EXISTS idx_event_type event_type TYPE set(1024) GRANULARITY 4");
    execute("ALTER TABLE " + eventTable + " ADD INDEX IF NOT EXISTS idx_event_asset asset_uid TYPE bloom_filter(0.01) GRANULARITY 4");
  }

  public List<RawTelemetryRow> fetchRawTelemetryRows(String cursorValue, int limit) {
    String table = tableReference(properties.clickhouse().database(), properties.clickhouse().rawTable());
    String where = cursorValue == null || cursorValue.isBlank() ? "" : "where " + cursorWhere(cursorValue);
    String sql = """
        SELECT received_at, source_id, item_kind, item_type, item_key, event_json
        FROM %s
        %s
        ORDER BY received_at, source_id, ifNull(item_key, '')
        LIMIT %d
        FORMAT JSONEachRow
        """.formatted(table, where, limit);
    String body = post(sql, "").body(String.class);
    if (body == null || body.isBlank()) {
      return List.of();
    }
    List<RawTelemetryRow> rows = new ArrayList<>();
    for (String line : body.split("\\R")) {
      if (line.isBlank()) {
        continue;
      }
      try {
        JsonNode node = OBJECT_MAPPER.readTree(line);
        rows.add(new RawTelemetryRow(
            parseInstant(node.path("received_at").asText()),
            node.path("source_id").asText(),
            nullableText(node, "item_kind"),
            nullableText(node, "item_type"),
            nullableText(node, "item_key"),
            node.path("event_json").asText("{}")));
      } catch (JsonProcessingException exception) {
        throw new IllegalStateException("invalid ClickHouse raw telemetry row", exception);
      }
    }
    return rows;
  }

  public void insertCanonicalRecords(List<CanonicalTelemetryRecord> records) {
    insertMetrics(records.stream().filter(record -> record.kind() == CanonicalTelemetryRecord.Kind.METRIC).toList());
    insertStates(records.stream().filter(record -> record.kind() == CanonicalTelemetryRecord.Kind.STATE).toList());
    insertEvents(records.stream().filter(record -> record.kind() == CanonicalTelemetryRecord.Kind.EVENT).toList());
  }

  public List<TrafficQueryService.InterfaceTraffic> queryInterfaceTraffic(String range, String assetUid) {
    String rangeInterval = rangeInterval(range);
    return TrafficInterfaceFilter.visibleTrafficRows(queryCanonicalInterfaceTraffic(rangeInterval, assetUid)).stream()
        .sorted(Comparator.comparingDouble((TrafficQueryService.InterfaceTraffic row) -> row.inBps() + row.outBps()).reversed())
        .toList();
  }

  public List<DiskIo> queryDiskIo(String range, String assetUid) {
    String rangeInterval = rangeInterval(range);
    return queryCanonicalDiskIo(rangeInterval, assetUid).stream()
        .sorted(Comparator.comparingDouble((DiskIo row) -> row.readBps() + row.writeBps()).reversed())
        .toList();
  }

  public List<MetricSample> queryLatestMetricSamples(String range, String assetUid) {
    String rangeInterval = rangeInterval(range);
    return queryCanonicalLatestMetricSamples(rangeInterval, assetUid).stream()
        .sorted(Comparator.comparing(MetricSample::observedAt).reversed())
        .toList();
  }

  public List<MetricSample> queryMetricSeriesSamples(String range, String bucket, String assetUid) {
    String rangeInterval = rangeInterval(range);
    String bucketInterval = bucketInterval(range, bucket);
    return preferMetricSources(queryCanonicalMetricSeriesSamples(rangeInterval, bucketInterval, assetUid)).stream()
        .sorted(Comparator.comparing(MetricSample::observedAt))
        .toList();
  }

  private List<MetricSample> queryCanonicalLatestMetricSamples(String rangeInterval, String assetUid) {
    String table = queryTable("manager_metric_samples");
    String assetFilter = assetUid == null || assetUid.isBlank() ? "" : "AND asset_uid = " + sqlString(assetUid);
    String sql = """
        SELECT
          asset_uid,
          source_type,
          source_id,
          metric_name,
          value,
          unit,
          interface_name,
          mount_point,
          device_name,
          labels_payload_json AS labels_json,
          latest_observed_at AS observed_at
        FROM (
          SELECT
            asset_uid,
            source_type,
            source_id,
            metric_name,
            JSONExtractString(labels_json, 'interface') AS interface_name,
            JSONExtractString(labels_json, 'mount_point') AS mount_point,
            JSONExtractString(labels_json, 'device') AS device_name,
            argMax(metric_value, observed_at) AS value,
            argMax(unit, observed_at) AS unit,
            argMax(labels_json, observed_at) AS labels_payload_json,
            max(observed_at) AS latest_observed_at
          FROM %s
          WHERE observed_at >= now() - %s
            AND asset_uid != ''
            %s
            %s
          GROUP BY asset_uid, source_type, source_id, metric_name, interface_name, mount_point, device_name
        )
        ORDER BY latest_observed_at DESC
        LIMIT 4000
        FORMAT JSONEachRow
        """.formatted(table, rangeInterval, assetFilter, assetMetricCanonicalFilter());
    return queryMetricSampleRows(sql);
  }

  private List<MetricSample> queryRawLatestMetricSamples(String rangeInterval, String assetUid) {
    String table = tableReference(properties.clickhouse().database(), properties.clickhouse().rawTable());
    String assetFilter = assetUid == null || assetUid.isBlank() ? "" : "AND source_id = " + sqlString(assetUid);
    String sql = """
        SELECT
          source_id AS asset_uid,
          'AGENT' AS source_type,
          if(metric_name_payload = '', item_key, metric_name_payload) AS metric_name,
          value,
          unit,
          interface_name,
          mount_point,
          device_name,
          labels_json,
          observed_at
        FROM (
          SELECT
            source_id,
            item_key,
            argMax(JSONExtractString(payload_json, 'metric_name'), received_at) AS metric_name_payload,
            argMax(JSONExtractFloat(payload_json, 'value'), received_at) AS value,
            argMax(JSONExtractString(payload_json, 'unit'), received_at) AS unit,
            argMax(JSONExtractString(payload_json, 'interface'), received_at) AS interface_name,
            argMax(JSONExtractString(payload_json, 'mount_point'), received_at) AS mount_point,
            argMax(JSONExtractString(payload_json, 'device'), received_at) AS device_name,
            argMax(payload_json, received_at) AS labels_json,
            max(received_at) AS observed_at
          FROM (
            SELECT
              received_at,
              source_id,
              item_key,
              %s AS payload_json
            FROM %s
            WHERE received_at >= now() - %s
              AND item_kind = 'metric'
              AND source_id != ''
              %s
              %s
          )
          GROUP BY source_id, item_key
        )
        WHERE metric_name_payload != '' OR item_key != ''
        ORDER BY observed_at DESC
        LIMIT 4000
        FORMAT JSONEachRow
        """.formatted(rawPayloadSql(), table, rangeInterval, assetFilter, assetMetricRawFilter());
    return queryMetricSampleRows(sql);
  }

  private List<MetricSample> queryCanonicalMetricSeriesSamples(String rangeInterval, String bucketInterval, String assetUid) {
    String table = queryTable("manager_metric_samples");
    String assetFilter = assetUid == null || assetUid.isBlank() ? "" : "AND asset_uid = " + sqlString(assetUid);
    String sql = """
        SELECT
          asset_uid,
          source_type,
          source_id,
          metric_name,
          value,
          unit,
          interface_name,
          mount_point,
          device_name,
          labels_payload_json AS labels_json,
          latest_observed_at AS last_seen_at,
          bucket_at AS observed_at
        FROM (
          SELECT
            asset_uid,
            source_type,
            source_id,
            metric_name,
            max(observed_at) AS latest_observed_at,
            avg(metric_value) AS value,
            any(unit) AS unit,
            JSONExtractString(labels_json, 'interface') AS interface_name,
            JSONExtractString(labels_json, 'mount_point') AS mount_point,
            JSONExtractString(labels_json, 'device') AS device_name,
            any(labels_json) AS labels_payload_json,
            toStartOfInterval(observed_at, %s) AS bucket_at
          FROM %s
          WHERE observed_at >= now() - %s
            AND asset_uid != ''
            %s
            %s
          GROUP BY bucket_at, asset_uid, source_type, source_id, metric_name, interface_name, mount_point, device_name
        )
        ORDER BY observed_at ASC
        LIMIT 8000
        FORMAT JSONEachRow
        """.formatted(bucketInterval, table, rangeInterval, assetFilter, assetMetricCanonicalFilter());
    return queryMetricSampleRows(sql);
  }

  private List<MetricSample> queryRawMetricSeriesSamples(String rangeInterval, String bucketInterval, String assetUid) {
    String table = tableReference(properties.clickhouse().database(), properties.clickhouse().rawTable());
    String assetFilter = assetUid == null || assetUid.isBlank() ? "" : "AND source_id = " + sqlString(assetUid);
    String sql = """
        SELECT
          source_id AS asset_uid,
          'AGENT' AS source_type,
          if(metric_name_payload = '', item_key, metric_name_payload) AS metric_name,
          avg(value) AS value,
          any(unit) AS unit,
          interface_name,
          mount_point,
          device_name,
          any(labels_json) AS labels_json,
          bucket AS observed_at
        FROM (
          SELECT
            toStartOfInterval(received_at, %s) AS bucket,
            source_id,
            item_key,
            JSONExtractString(payload_json, 'metric_name') AS metric_name_payload,
            JSONExtractFloat(payload_json, 'value') AS value,
            JSONExtractString(payload_json, 'unit') AS unit,
            JSONExtractString(payload_json, 'interface') AS interface_name,
            JSONExtractString(payload_json, 'mount_point') AS mount_point,
            JSONExtractString(payload_json, 'device') AS device_name,
            payload_json AS labels_json
          FROM (
            SELECT
              received_at,
              source_id,
              item_key,
              %s AS payload_json
            FROM %s
            WHERE received_at >= now() - %s
              AND item_kind = 'metric'
              AND source_id != ''
              %s
              %s
          )
        )
        WHERE metric_name_payload != '' OR item_key != ''
        GROUP BY bucket, source_id, item_key, metric_name_payload, interface_name, mount_point, device_name
        ORDER BY observed_at ASC
        LIMIT 8000
        FORMAT JSONEachRow
        """.formatted(bucketInterval, rawPayloadSql(), table, rangeInterval, assetFilter, assetMetricRawFilter());
    return queryMetricSampleRows(sql);
  }

  private List<TrafficQueryService.InterfaceTraffic> queryCanonicalInterfaceTraffic(String rangeInterval, String assetUid) {
    String table = queryTable("manager_metric_samples");
    String assetFilter = assetUid == null || assetUid.isBlank() ? "" : "AND asset_uid = " + sqlString(assetUid);
    String sql = """
        SELECT
          asset_uid,
          interface_name,
          if(in_rate_count > 0, in_latest_bps, in_counter_bps) AS in_bps,
          if(out_rate_count > 0, out_latest_bps, out_counter_bps) AS out_bps,
          utilization_pct,
          errors,
          discards
        FROM (
          SELECT *, row_number() OVER (PARTITION BY asset_uid, interface_name
            ORDER BY (in_rate_count > 0 OR out_rate_count > 0 OR in_counter_valid OR out_counter_valid) DESC,
              latest_observed_at >= now() - INTERVAL 10 MINUTE DESC,
              source_type = 'AGENT' DESC, latest_observed_at DESC, source_id ASC) AS source_rank
          FROM (
          SELECT
            asset_uid,
            source_type,
            source_id,
            max(observed_at) AS latest_observed_at,
            countIf(metric_name = 'interface.in.bps') AS in_rate_count,
            countIf(metric_name = 'interface.out.bps') AS out_rate_count,
            (countIf(metric_name IN ('interface.in.bytes', 'host.network.rx_bytes')) >= 2 AND maxIf(observed_at, metric_name IN ('interface.in.bytes', 'host.network.rx_bytes')) > minIf(observed_at, metric_name IN ('interface.in.bytes', 'host.network.rx_bytes'))
              AND argMaxIf(metric_value, observed_at, metric_name IN ('interface.in.bytes', 'host.network.rx_bytes')) >= argMinIf(metric_value, observed_at, metric_name IN ('interface.in.bytes', 'host.network.rx_bytes'))) AS in_counter_valid,
            (countIf(metric_name IN ('interface.out.bytes', 'host.network.tx_bytes')) >= 2 AND maxIf(observed_at, metric_name IN ('interface.out.bytes', 'host.network.tx_bytes')) > minIf(observed_at, metric_name IN ('interface.out.bytes', 'host.network.tx_bytes'))
              AND argMaxIf(metric_value, observed_at, metric_name IN ('interface.out.bytes', 'host.network.tx_bytes')) >= argMinIf(metric_value, observed_at, metric_name IN ('interface.out.bytes', 'host.network.tx_bytes'))) AS out_counter_valid,
            JSONExtractString(labels_json, 'interface') AS interface_name,
            argMaxIf(metric_value, observed_at, metric_name = 'interface.in.bps') AS in_latest_bps,
            argMaxIf(metric_value, observed_at, metric_name = 'interface.out.bps') AS out_latest_bps,
            if(
              dateDiff('second', minIf(observed_at, metric_name IN ('interface.in.bytes', 'host.network.rx_bytes')), maxIf(observed_at, metric_name IN ('interface.in.bytes', 'host.network.rx_bytes'))) > 0,
              greatest(0, (argMaxIf(metric_value, observed_at, metric_name IN ('interface.in.bytes', 'host.network.rx_bytes')) - argMinIf(metric_value, observed_at, metric_name IN ('interface.in.bytes', 'host.network.rx_bytes'))) * 8
                / dateDiff('second', minIf(observed_at, metric_name IN ('interface.in.bytes', 'host.network.rx_bytes')), maxIf(observed_at, metric_name IN ('interface.in.bytes', 'host.network.rx_bytes')))),
              0
            ) AS in_counter_bps,
            if(
              dateDiff('second', minIf(observed_at, metric_name IN ('interface.out.bytes', 'host.network.tx_bytes')), maxIf(observed_at, metric_name IN ('interface.out.bytes', 'host.network.tx_bytes'))) > 0,
              greatest(0, (argMaxIf(metric_value, observed_at, metric_name IN ('interface.out.bytes', 'host.network.tx_bytes')) - argMinIf(metric_value, observed_at, metric_name IN ('interface.out.bytes', 'host.network.tx_bytes'))) * 8
                / dateDiff('second', minIf(observed_at, metric_name IN ('interface.out.bytes', 'host.network.tx_bytes')), maxIf(observed_at, metric_name IN ('interface.out.bytes', 'host.network.tx_bytes')))),
              0
            ) AS out_counter_bps,
            argMaxIf(metric_value, observed_at, metric_name = 'interface.utilization.pct') AS utilization_pct,
            toUInt64(argMaxIf(metric_value, observed_at, metric_name = 'interface.in.errors'))
              + toUInt64(argMaxIf(metric_value, observed_at, metric_name = 'interface.out.errors')) AS errors,
            toUInt64(argMaxIf(metric_value, observed_at, metric_name = 'interface.in.discards'))
              + toUInt64(argMaxIf(metric_value, observed_at, metric_name = 'interface.out.discards')) AS discards
          FROM %s
          WHERE observed_at >= now() - %s
            AND JSONExtractString(labels_json, 'interface') != ''
            %s
            %s
          GROUP BY asset_uid, source_type, source_id, interface_name
          )
          WHERE in_rate_count > 0 OR out_rate_count > 0 OR in_counter_valid OR out_counter_valid
            OR errors > 0 OR discards > 0
        )
        WHERE source_rank = 1 AND (in_bps > 0 OR out_bps > 0 OR errors > 0 OR discards > 0)
        ORDER BY in_bps + out_bps DESC
        LIMIT 200
        FORMAT JSONEachRow
        """.formatted(table, rangeInterval, assetFilter, TrafficInterfaceFilter.sqlVisibleInterfacePredicate("JSONExtractString(labels_json, 'interface')"));
    return queryInterfaceTrafficRows(sql);
  }

  private List<TrafficQueryService.InterfaceTraffic> queryRawAgentInterfaceTraffic(String rangeInterval, String assetUid) {
    String table = tableReference(properties.clickhouse().database(), properties.clickhouse().rawTable());
    String assetFilter = assetUid == null || assetUid.isBlank() ? "" : "AND source_id = " + sqlString(assetUid);
    String sql = """
        SELECT
          asset_uid,
          interface_name,
          sumIf(bps, direction = 'in') AS in_bps,
          sumIf(bps, direction = 'out') AS out_bps,
          0 AS utilization_pct,
          0 AS errors,
          0 AS discards
        FROM (
          SELECT
            asset_uid,
            interface_name,
            direction,
            if(elapsed_seconds > 0, greatest(0, (last_value - first_value) * 8 / elapsed_seconds), 0) AS bps
          FROM (
            SELECT
              source_id AS asset_uid,
              interface_name,
              direction,
              argMin(value, received_at) AS first_value,
              argMax(value, received_at) AS last_value,
              dateDiff('second', min(received_at), max(received_at)) AS elapsed_seconds
            FROM (
              SELECT
                received_at,
                source_id,
                JSONExtractString(payload_json, 'interface') AS interface_name,
                multiIf(
                  lower(JSONExtractString(payload_json, 'direction')) IN ('ingress', 'in', 'rx')
                    OR JSONExtractString(payload_json, 'metric_name') = 'host.network.rx_bytes'
                    OR startsWith(item_key, 'host.network.rx_bytes'),
                  'in',
                  lower(JSONExtractString(payload_json, 'direction')) IN ('egress', 'out', 'tx')
                    OR JSONExtractString(payload_json, 'metric_name') = 'host.network.tx_bytes'
                    OR startsWith(item_key, 'host.network.tx_bytes'),
                  'out',
                  ''
                ) AS direction,
                JSONExtractFloat(payload_json, 'value') AS value
              FROM (
                SELECT
                  received_at,
                  source_id,
                  item_key,
                  multiIf(
                    JSONExtractRaw(event_json, 'payload') != '',
                    JSONExtractRaw(event_json, 'payload'),
                    JSONExtractRaw(JSONExtractRaw(event_json, 'additionalAttributes'), 'payload') != '',
                    JSONExtractRaw(JSONExtractRaw(event_json, 'additionalAttributes'), 'payload'),
                    JSONExtractRaw(JSONExtractString(JSONExtractRaw(event_json, 'common'), 'rawLog'), 'payload') != '',
                    JSONExtractRaw(JSONExtractString(JSONExtractRaw(event_json, 'common'), 'rawLog'), 'payload'),
                    '{}'
                  ) AS payload_json
                FROM %s
                WHERE received_at >= now() - %s
                  AND item_kind = 'metric'
                  AND source_id != ''
                  AND (item_type = 'network' OR startsWith(item_key, 'host.network.'))
                  %s
              )
            )
            WHERE interface_name != ''
              AND direction != ''
              %s
            GROUP BY source_id, interface_name, direction
          )
        )
        GROUP BY asset_uid, interface_name
        HAVING in_bps > 0 OR out_bps > 0
        ORDER BY in_bps + out_bps DESC
        LIMIT 200
        FORMAT JSONEachRow
        """.formatted(table, rangeInterval, assetFilter, TrafficInterfaceFilter.sqlVisibleInterfacePredicate("interface_name"));
    return queryInterfaceTrafficRows(sql);
  }

  private List<DiskIo> queryCanonicalDiskIo(String rangeInterval, String assetUid) {
    String table = queryTable("manager_metric_samples");
    String assetFilter = assetUid == null || assetUid.isBlank() ? "" : "AND asset_uid = " + sqlString(assetUid);
    String sql = """
        SELECT
          asset_uid,
          device_name,
          if(read_latest_bps > 0, read_latest_bps, read_counter_bps) AS read_bps,
          if(write_latest_bps > 0, write_latest_bps, write_counter_bps) AS write_bps,
          if(read_latest_iops > 0, read_latest_iops, read_counter_iops) AS read_iops,
          if(write_latest_iops > 0, write_latest_iops, write_counter_iops) AS write_iops,
          least(100, if(io_latest_pct > 0, io_latest_pct, io_counter_pct)) AS utilization_pct
        FROM (
          SELECT *, row_number() OVER (PARTITION BY asset_uid, device_name
            ORDER BY latest_observed_at >= now() - INTERVAL 10 MINUTE DESC,
              source_type = 'AGENT' DESC, latest_observed_at DESC, source_id ASC) AS source_rank
          FROM (
          SELECT
            asset_uid, source_type, source_id, max(observed_at) AS latest_observed_at,
            JSONExtractString(labels_json, 'device') AS device_name,
            argMaxIf(metric_value, observed_at, metric_name = 'host.disk.read_bps') AS read_latest_bps,
            argMaxIf(metric_value, observed_at, metric_name = 'host.disk.write_bps') AS write_latest_bps,
            argMaxIf(metric_value, observed_at, metric_name = 'host.disk.read_iops') AS read_latest_iops,
            argMaxIf(metric_value, observed_at, metric_name = 'host.disk.write_iops') AS write_latest_iops,
            argMaxIf(metric_value, observed_at, metric_name = 'host.disk.io_utilization_pct') AS io_latest_pct,
            if(
              dateDiff('second', minIf(observed_at, metric_name = 'host.disk.read_bytes'), maxIf(observed_at, metric_name = 'host.disk.read_bytes')) > 0,
              greatest(0, (argMaxIf(metric_value, observed_at, metric_name = 'host.disk.read_bytes') - argMinIf(metric_value, observed_at, metric_name = 'host.disk.read_bytes'))
                / dateDiff('second', minIf(observed_at, metric_name = 'host.disk.read_bytes'), maxIf(observed_at, metric_name = 'host.disk.read_bytes'))),
              0
            ) AS read_counter_bps,
            if(
              dateDiff('second', minIf(observed_at, metric_name = 'host.disk.write_bytes'), maxIf(observed_at, metric_name = 'host.disk.write_bytes')) > 0,
              greatest(0, (argMaxIf(metric_value, observed_at, metric_name = 'host.disk.write_bytes') - argMinIf(metric_value, observed_at, metric_name = 'host.disk.write_bytes'))
                / dateDiff('second', minIf(observed_at, metric_name = 'host.disk.write_bytes'), maxIf(observed_at, metric_name = 'host.disk.write_bytes'))),
              0
            ) AS write_counter_bps,
            if(
              dateDiff('second', minIf(observed_at, metric_name = 'host.disk.read_ops'), maxIf(observed_at, metric_name = 'host.disk.read_ops')) > 0,
              greatest(0, (argMaxIf(metric_value, observed_at, metric_name = 'host.disk.read_ops') - argMinIf(metric_value, observed_at, metric_name = 'host.disk.read_ops'))
                / dateDiff('second', minIf(observed_at, metric_name = 'host.disk.read_ops'), maxIf(observed_at, metric_name = 'host.disk.read_ops'))),
              0
            ) AS read_counter_iops,
            if(
              dateDiff('second', minIf(observed_at, metric_name = 'host.disk.write_ops'), maxIf(observed_at, metric_name = 'host.disk.write_ops')) > 0,
              greatest(0, (argMaxIf(metric_value, observed_at, metric_name = 'host.disk.write_ops') - argMinIf(metric_value, observed_at, metric_name = 'host.disk.write_ops'))
                / dateDiff('second', minIf(observed_at, metric_name = 'host.disk.write_ops'), maxIf(observed_at, metric_name = 'host.disk.write_ops'))),
              0
            ) AS write_counter_iops,
            if(
              dateDiff('second', minIf(observed_at, metric_name = 'host.disk.io_time_ms'), maxIf(observed_at, metric_name = 'host.disk.io_time_ms')) > 0,
              least(100, greatest(0, (argMaxIf(metric_value, observed_at, metric_name = 'host.disk.io_time_ms') - argMinIf(metric_value, observed_at, metric_name = 'host.disk.io_time_ms'))
                / dateDiff('second', minIf(observed_at, metric_name = 'host.disk.io_time_ms'), maxIf(observed_at, metric_name = 'host.disk.io_time_ms')) / 10)),
              0
            ) AS io_counter_pct
          FROM %s
          WHERE observed_at >= now() - %s
            AND JSONExtractString(labels_json, 'device') != ''
            %s
          GROUP BY asset_uid, source_type, source_id, device_name
          )
        )
        WHERE source_rank = 1 AND (read_bps > 0 OR write_bps > 0 OR read_iops > 0 OR write_iops > 0 OR utilization_pct > 0)
        ORDER BY read_bps + write_bps DESC
        LIMIT 500
        FORMAT JSONEachRow
        """.formatted(table, rangeInterval, assetFilter);
    return queryDiskIoRows(sql);
  }

  private List<DiskIo> queryRawAgentDiskIo(String rangeInterval, String assetUid) {
    String table = tableReference(properties.clickhouse().database(), properties.clickhouse().rawTable());
    String assetFilter = assetUid == null || assetUid.isBlank() ? "" : "AND source_id = " + sqlString(assetUid);
    String sql = """
        SELECT
          asset_uid,
          device_name,
          if(read_latest_bps > 0, read_latest_bps, read_counter_bps) AS read_bps,
          if(write_latest_bps > 0, write_latest_bps, write_counter_bps) AS write_bps,
          if(read_latest_iops > 0, read_latest_iops, read_counter_iops) AS read_iops,
          if(write_latest_iops > 0, write_latest_iops, write_counter_iops) AS write_iops,
          least(100, if(io_latest_pct > 0, io_latest_pct, io_counter_pct)) AS utilization_pct
        FROM (
          SELECT
            asset_uid,
            device_name,
            argMaxIf(value, received_at, metric_name = 'host.disk.read_bps') AS read_latest_bps,
            argMaxIf(value, received_at, metric_name = 'host.disk.write_bps') AS write_latest_bps,
            argMaxIf(value, received_at, metric_name = 'host.disk.read_iops') AS read_latest_iops,
            argMaxIf(value, received_at, metric_name = 'host.disk.write_iops') AS write_latest_iops,
            argMaxIf(value, received_at, metric_name = 'host.disk.io_utilization_pct') AS io_latest_pct,
            if(
              dateDiff('second', minIf(received_at, metric_name = 'host.disk.read_bytes'), maxIf(received_at, metric_name = 'host.disk.read_bytes')) > 0,
              greatest(0, (argMaxIf(value, received_at, metric_name = 'host.disk.read_bytes') - argMinIf(value, received_at, metric_name = 'host.disk.read_bytes'))
                / dateDiff('second', minIf(received_at, metric_name = 'host.disk.read_bytes'), maxIf(received_at, metric_name = 'host.disk.read_bytes'))),
              0
            ) AS read_counter_bps,
            if(
              dateDiff('second', minIf(received_at, metric_name = 'host.disk.write_bytes'), maxIf(received_at, metric_name = 'host.disk.write_bytes')) > 0,
              greatest(0, (argMaxIf(value, received_at, metric_name = 'host.disk.write_bytes') - argMinIf(value, received_at, metric_name = 'host.disk.write_bytes'))
                / dateDiff('second', minIf(received_at, metric_name = 'host.disk.write_bytes'), maxIf(received_at, metric_name = 'host.disk.write_bytes'))),
              0
            ) AS write_counter_bps,
            if(
              dateDiff('second', minIf(received_at, metric_name = 'host.disk.read_ops'), maxIf(received_at, metric_name = 'host.disk.read_ops')) > 0,
              greatest(0, (argMaxIf(value, received_at, metric_name = 'host.disk.read_ops') - argMinIf(value, received_at, metric_name = 'host.disk.read_ops'))
                / dateDiff('second', minIf(received_at, metric_name = 'host.disk.read_ops'), maxIf(received_at, metric_name = 'host.disk.read_ops'))),
              0
            ) AS read_counter_iops,
            if(
              dateDiff('second', minIf(received_at, metric_name = 'host.disk.write_ops'), maxIf(received_at, metric_name = 'host.disk.write_ops')) > 0,
              greatest(0, (argMaxIf(value, received_at, metric_name = 'host.disk.write_ops') - argMinIf(value, received_at, metric_name = 'host.disk.write_ops'))
                / dateDiff('second', minIf(received_at, metric_name = 'host.disk.write_ops'), maxIf(received_at, metric_name = 'host.disk.write_ops'))),
              0
            ) AS write_counter_iops,
            if(
              dateDiff('second', minIf(received_at, metric_name = 'host.disk.io_time_ms'), maxIf(received_at, metric_name = 'host.disk.io_time_ms')) > 0,
              least(100, greatest(0, (argMaxIf(value, received_at, metric_name = 'host.disk.io_time_ms') - argMinIf(value, received_at, metric_name = 'host.disk.io_time_ms'))
                / dateDiff('second', minIf(received_at, metric_name = 'host.disk.io_time_ms'), maxIf(received_at, metric_name = 'host.disk.io_time_ms')) / 10)),
              0
            ) AS io_counter_pct
          FROM (
            SELECT
              received_at,
              source_id AS asset_uid,
              if(JSONExtractString(payload_json, 'metric_name') = '', item_key, JSONExtractString(payload_json, 'metric_name')) AS metric_name,
              JSONExtractString(payload_json, 'device') AS device_name,
              JSONExtractFloat(payload_json, 'value') AS value
            FROM (
              SELECT
                received_at,
                source_id,
                item_key,
                %s AS payload_json
              FROM %s
              WHERE received_at >= now() - %s
                AND item_kind = 'metric'
                AND source_id != ''
                AND startsWith(item_key, 'host.disk.')
                %s
            )
          )
          WHERE device_name != ''
          GROUP BY asset_uid, device_name
        )
        WHERE read_bps > 0 OR write_bps > 0 OR read_iops > 0 OR write_iops > 0 OR utilization_pct > 0
        ORDER BY read_bps + write_bps DESC
        LIMIT 500
        FORMAT JSONEachRow
        """.formatted(rawPayloadSql(), table, rangeInterval, assetFilter);
    return queryDiskIoRows(sql);
  }

  private List<DiskIo> queryDiskIoRows(String sql) {
    return queryJsonRows(sql).stream()
        .map(row -> new DiskIo(
            stringValue(row.get("asset_uid")),
            stringValue(row.get("device_name")),
            doubleValue(row.get("read_bps")),
            doubleValue(row.get("write_bps")),
            doubleValue(row.get("read_iops")),
            doubleValue(row.get("write_iops")),
            doubleValue(row.get("utilization_pct"))))
        .filter(row -> row.assetUid() != null && !row.assetUid().isBlank())
        .filter(row -> row.deviceName() != null && !row.deviceName().isBlank())
        .toList();
  }

  private List<TrafficQueryService.InterfaceTraffic> queryInterfaceTrafficRows(String sql) {
    return queryJsonRows(sql).stream()
        .map(row -> new TrafficQueryService.InterfaceTraffic(
            stringValue(row.get("asset_uid")),
            stringValue(row.get("interface_name")),
            doubleValue(row.get("in_bps")),
            doubleValue(row.get("out_bps")),
            doubleValue(row.get("utilization_pct")),
            longValue(row.get("errors")),
            longValue(row.get("discards")),
            "up"))
        .filter(row -> row.assetUid() != null && !row.assetUid().isBlank())
        .filter(row -> row.interfaceName() != null && !row.interfaceName().isBlank())
        .filter(row -> TrafficInterfaceFilter.isVisibleTrafficInterface(row.interfaceName()))
        .toList();
  }

  private List<MetricSample> queryMetricSampleRows(String sql) {
    return queryJsonRows(sql).stream()
        .map(row -> new MetricSample(
            stringValue(row.get("asset_uid")),
            stringValue(row.get("source_type")),
            stringValue(row.get("metric_name")),
            doubleValue(row.get("value")),
            stringValue(row.get("unit")),
            parseInstant(stringValue(row.get("observed_at"))),
            stringValue(row.get("interface_name")),
            stringValue(row.get("mount_point")),
            stringValue(row.get("device_name")),
            stringValue(row.get("labels_json")), stringValue(row.get("source_id")),
            parseInstant(stringValue(row.getOrDefault("last_seen_at", row.get("observed_at"))))))
        .filter(row -> row.assetUid() != null && !row.assetUid().isBlank())
        .filter(row -> row.metricName() != null && !row.metricName().isBlank())
        .toList();
  }

  private static String rawPayloadSql() {
    return """
        multiIf(
          JSONExtractRaw(event_json, 'payload') != '',
          JSONExtractRaw(event_json, 'payload'),
          JSONExtractRaw(JSONExtractRaw(event_json, 'additionalAttributes'), 'payload') != '',
          JSONExtractRaw(JSONExtractRaw(event_json, 'additionalAttributes'), 'payload'),
          JSONExtractRaw(JSONExtractString(JSONExtractRaw(event_json, 'common'), 'rawLog'), 'payload') != '',
          JSONExtractRaw(JSONExtractString(JSONExtractRaw(event_json, 'common'), 'rawLog'), 'payload'),
          '{}'
        )
        """;
  }

  static String assetMetricCanonicalFilter() {
    return """
        AND (
          metric_name IN (
            'cpu.usage',
            'host.cpu.usage_percent',
            'host.cpu.count',
            'agent.host.cpu_count',
            'memory.usage',
            'host.memory.total_bytes',
            'host.memory.available_bytes',
            'host.temperature.celsius',
            'disk.usage',
            'host.load.1',
            'host.load.5',
            'host.load.15',
            'host.load.normalized_1'
          )
          OR startsWith(metric_name, 'host.disk.')
          OR startsWith(metric_name, 'host.network.')
          OR startsWith(metric_name, 'interface.')
          OR startsWith(metric_name, 'system.')
        )
        """;
  }

  static String assetMetricRawFilter() {
    return """
        AND (
          item_key IN (
            'cpu.usage',
            'host.cpu.usage_percent',
            'host.cpu.count',
            'agent.host.cpu_count',
            'memory.usage',
            'host.memory.total_bytes',
            'host.memory.available_bytes',
            'host.temperature.celsius',
            'disk.usage',
            'host.load.1',
            'host.load.5',
            'host.load.15',
            'host.load.normalized_1'
          )
          OR startsWith(item_key, 'host.disk.')
          OR startsWith(item_key, 'host.network.')
          OR startsWith(item_key, 'interface.')
          OR startsWith(item_key, 'system.')
        )
        """;
  }

  public List<ObservedAgentSource> fetchObservedAgentSources() {
    String table = queryTable("manager_state_snapshots");
    List<Map<String, Object>> rows = queryJsonRows("""
        WITH coalesce(
          nullIf(JSONExtractString(state_json, 'additionalAttributes', 'payload', 'management_ip'), ''),
          nullIf(JSONExtractString(state_json, 'additionalAttributes', 'payload', 'ip_address'), ''),
          nullIf(JSONExtractString(state_json, 'management_ip'), ''),
          JSONExtractString(state_json, 'ip_address')) AS reported_ip
        SELECT
          source_id,
          max(observed_at) AS last_seen_at,
          argMax(asset_uid, tuple(observed_at, asset_uid)) AS latest_asset_uid,
          argMin(asset_uid, tuple(-toUnixTimestamp64Milli(observed_at), asset_uid)) AS first_latest_asset_uid,
          argMax(reported_ip, tuple(observed_at, reported_ip)) AS latest_ip,
          argMin(reported_ip, tuple(-toUnixTimestamp64Milli(observed_at), reported_ip)) AS first_latest_ip,
          argMax(state_json, tuple(observed_at, asset_uid, state_json)) AS identity_json
        FROM %s
        WHERE asset_uid != '' AND source_id != ''
          AND source_type = 'AGENT'
          AND state_type = 'identity'
        GROUP BY source_id
        ORDER BY last_seen_at DESC, source_id
        LIMIT 500
        FORMAT JSONEachRow
        """.formatted(table));
    return rows.stream()
        .map(row -> new ObservedAgentSource(
            stringValue(row.get("source_id")),
            parseInstant(stringValue(row.get("last_seen_at"))),
            stringValue(row.get("identity_json")),
            stringValue(row.get("latest_asset_uid")),
            !java.util.Objects.equals(row.get("latest_asset_uid"), row.get("first_latest_asset_uid")),
            !java.util.Objects.equals(row.get("latest_ip"), row.get("first_latest_ip"))))
        .filter(source -> source.sourceId() != null && !source.sourceId().isBlank())
        .toList();
  }

  public List<ObservedAgentInterface> fetchObservedAgentInterfaces() {
    String table = queryTable("manager_state_snapshots");
    return latestAgentInterfaces("SELECT * FROM " + table
        + " WHERE source_type = 'AGENT' AND state_type = 'interface' AND source_id != '' AND asset_uid != ''"
        + " AND state_key != '' AND observed_at >= now() - INTERVAL 2 DAY", "LIMIT 2000");
  }

  private List<ObservedAgentInterface> latestAgentInterfaces(String input, String limit) {
    return queryJsonRows("""
        SELECT source_id, state_key, max(observed_at) AS last_seen_at,
          argMax(tuple(asset_uid,state_json), tuple(observed_at,asset_uid,state_json)) AS latest,
          argMin(tuple(asset_uid,state_json), tuple(-toUnixTimestamp64Milli(observed_at),asset_uid,state_json))
            AS first_latest,
          tupleElement(latest,1) AS latest_owner, tupleElement(latest,2) AS snapshot,
          latest != first_latest AS conflicted
        FROM (%s)
        GROUP BY source_id, state_key
        ORDER BY last_seen_at DESC, source_id, state_key
        %s
        FORMAT JSONEachRow
        """.formatted(input, limit)).stream()
        .map(row -> new ObservedAgentInterface(stringValue(row.get("source_id")),
            stringValue(row.get("latest_owner")), stringValue(row.get("state_key")),
            parseInstant(stringValue(row.get("last_seen_at"))), stringValue(row.get("snapshot")),
            Boolean.TRUE.equals(row.get("conflicted")) || "1".equals(stringValue(row.get("conflicted")))))
        .toList();
  }

  Map<String, Instant> queryLatestSyslogObservations(String assetUid) {
    String assetFilter = assetUid == null || assetUid.isBlank() ? "" : "AND asset_uid = " + sqlString(assetUid);
    List<Map<String, Object>> rows = queryJsonRows("""
        SELECT asset_uid, max(observed_at) AS last_seen_at
        FROM %s
        WHERE source_type = 'SYSLOG' AND asset_uid != ''
          AND observed_at >= now() - INTERVAL 30 DAY
          AND observed_at <= now() + INTERVAL 1 MINUTE
          %s
        GROUP BY asset_uid
        FORMAT JSONEachRow
        """.formatted(queryTable("manager_events"), assetFilter));
    Map<String, Instant> observations = new LinkedHashMap<>();
    for (Map<String, Object> row : rows) {
      observations.put(stringValue(row.get("asset_uid")), parseInstant(stringValue(row.get("last_seen_at"))));
    }
    return observations;
  }

  public Map<String, Object> queryAsuswrtInventory(String sourceId, String section, int offset) {
    String database = properties.clickhouse().database();
    String inventory = tableReference(database, "manager_asuswrt_inventory");
    List<Map<String, Object>> snapshots = queryJsonRows("""
        SELECT observed_at, payload FROM %s
        WHERE source_id = %s AND section = %s
        ORDER BY observed_at DESC LIMIT 1 FORMAT JSONEachRow
        """.formatted(inventory, sqlString(sourceId), sqlString(section)));
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("observedAt", snapshots.isEmpty() ? null : parseInstant(stringValue(snapshots.getFirst().get("observed_at"))).toString());
    JsonNode data = snapshots.isEmpty() ? OBJECT_MAPPER.createObjectNode() : jsonObject(snapshots.getFirst().get("payload"));
    if (!"security".equals(section)) {
      result.put("data", data);
      return result;
    }
    String history = tableReference(database, "manager_asuswrt_security");
    int pageSize = 100;
    List<Map<String, Object>> events = queryJsonRows("""
        SELECT event_id, event_at, observed_at, level, message FROM %s FINAL
        WHERE source_id = %s
        ORDER BY coalesce(event_at, observed_at) DESC, event_id DESC
        LIMIT %d OFFSET %d FORMAT JSONEachRow
        """.formatted(history, sqlString(sourceId), pageSize + 1, offset));
    var page = events.stream().limit(pageSize).map(row -> {
      Map<String, Object> event = new LinkedHashMap<>();
      event.put("eventId", row.get("event_id"));
      String eventAt = stringValue(row.get("event_at"));
      event.put("eventAt", eventAt == null || eventAt.isBlank() ? null : parseInstant(eventAt).toString());
      event.put("observedAt", parseInstant(stringValue(row.get("observed_at"))).toString());
      event.put("level", row.get("level"));
      event.put("message", row.get("message"));
      return event;
    }).toList();
    result.put("data", Map.of("events", page, "hasMore", events.size() > pageSize,
        "nextOffset", offset + page.size()));
    return result;
  }

  public record TopologySnapshot(String observedAt, JsonNode data) {}

  public record TopologyInterface(String sourceId, String assetUid, String name, String observedAt, List<String> addresses, String mac) {}

  public List<TopologyInterface> queryTopologyInterfaces() {
    var result = new ArrayList<TopologyInterface>();
    String input = currentStateInput(queryTable("manager_state_snapshots"),
        "AND source_type = 'AGENT' AND state_type = 'interface' AND source_id != '' AND state_key != ''"
        + " AND observed_at >= now() - INTERVAL 2 HOUR AND observed_at <= now() + INTERVAL 1 MINUTE");
    for (var adapter : latestAgentInterfaces(input + " SELECT * FROM eligible_states", "")) {
      if (adapter.conflicted()) continue;
      var body = jsonObject(adapter.snapshot());
      if (body.path("deleted").asBoolean() || !"up".equalsIgnoreCase(body.path("oper_status").asText()) || !body.path("addresses").isArray()) continue;
      var addresses = new ArrayList<String>();
      for (var address : body.path("addresses")) {
        if (address.isTextual() && !address.asText().isBlank()) addresses.add(address.asText());
      }
      if (!addresses.isEmpty()) result.add(new TopologyInterface(adapter.sourceId(), adapter.assetUid(), adapter.adapter(),
          adapter.observedAt().toString(), addresses, body.path("mac_address").asText("")));
    }
    return result;
  }

  public Map<String, Map<String, TopologySnapshot>> queryRecentRouterStructure() {
    return queryTopologySnapshots("source_id != '' AND section IN ('routes','ipv6','wireless','dhcp')"
        + " AND observed_at >= now() - INTERVAL 10 MINUTE AND observed_at <= now() + INTERVAL 1 MINUTE");
  }

  public Map<String, Map<String, TopologySnapshot>> queryAsuswrtTopology(List<String> sourceIds) {
    if (sourceIds.isEmpty()) return Map.of();
    String sources = String.join(", ", sourceIds.stream().distinct().map(ClickHouseClient::sqlString).toList());
    return queryTopologySnapshots("source_id IN (" + sources + ")");
  }

  private Map<String, Map<String, TopologySnapshot>> queryTopologySnapshots(String filter) {
    String inventory = tableReference(properties.clickhouse().database(), "manager_asuswrt_inventory");
    List<Map<String, Object>> snapshots;
    try {
      snapshots = queryJsonRows("""
          SELECT source_id, section, max(observed_at) AS latest_at, argMax(payload, observed_at) AS snapshot
          FROM %s WHERE %s
          GROUP BY source_id, section FORMAT JSONEachRow
          """.formatted(inventory, filter));
    } catch (RestClientResponseException e) {
      if (e.getResponseBodyAsString().contains("(UNKNOWN_TABLE)")) return Map.of();
      throw e;
    }

    Map<String, Map<String, TopologySnapshot>> result = new LinkedHashMap<>();
    for (var row : snapshots) {
      String section = stringValue(row.get("section"));
      JsonNode data = jsonObject(row.get("snapshot"));
      var summary = OBJECT_MAPPER.createObjectNode();
      switch (section) {
        case "wireless" -> {
          summary.set("radios", topologyRows(data, "radios", "interface", "ssid", "bssid", "channel", "channelSpec", "noiseDbm", "utilizationPct", "dfs"));
          summary.set("stations", topologyRows(data, "stations", "interface", "mac", "hostname", "address", "addressSource", "rssiDbm", "txKbps", "rxKbps", "connectedSeconds"));
        }
        case "dhcp" -> summary.set("leases", topologyRows(data, "leases", "mac", "address", "hostname", "expiresAt"));
        case "routes" -> {
          summary.set("routes", topologyRows(data, "routes", "destination", "gateway", "interface", "table", "metric", "type"));
          summary.put("policyCount", data.path("rules").size());
        }
        case "ipv6" -> {
          if (data.path("mode").isTextual()) summary.set("mode", data.get("mode"));
          summary.put("addressCount", data.path("addresses").size());
          summary.put("routeCount", data.path("routes").size());
          summary.put("neighborCount", data.path("neighbors").size());
          summary.set("addresses", topologyRows(data, "addresses", "interface", "address", "scope"));
          summary.set("routes", topologyRows(data, "routes", "destination", "gateway", "interface", "table", "metric", "type"));
          summary.set("neighbors", topologyRows(data, "neighbors", "interface", "address", "mac", "state"));
        }
        case "forwarding" -> {
          summary.put("configuredCount", data.path("configured").size());
          summary.put("activeCount", data.path("active").size());
        }
        case "connections" -> {
          int natCount = 0;
          for (JsonNode connection : data.path("connections")) {
            if (!connection.path("nat").asText("").isBlank()) natCount++;
          }
          summary.put("natCount", natCount);
        }
        case "security" -> {
          if (data.path("routerRecords").isIntegralNumber()) summary.set("routerRecords", data.get("routerRecords"));
        }
        default -> { continue; }
      }
      String at = parseInstant(stringValue(row.get("latest_at"))).toString();
      result.computeIfAbsent(stringValue(row.get("source_id")), ignored -> new LinkedHashMap<>())
          .put(section, new TopologySnapshot(at, summary));
    }
    return result;
  }

  private static JsonNode topologyRows(JsonNode data, String collection, String... fields) {
    var rows = OBJECT_MAPPER.createArrayNode();
    for (JsonNode row : data.path(collection)) {
      var projected = rows.addObject();
      for (String field : fields) {
        if (row.hasNonNull(field)) projected.set(field, row.get(field));
      }
    }
    return rows;
  }

  public record LogicalTopology(String source, long fromMs, long untilMs, boolean limited,
      List<Map<String, Object>> records, Map<String, Object> asusCoverage) {}

  public LogicalTopology queryLogicalTopology(String source, Instant until) {
    int limit = 5000;
    long end = until.toEpochMilli();
    long from = until.minus(Duration.ofMinutes(10)).toEpochMilli();
    String database = properties.clickhouse().database();
    if ("asus".equals(source)) {
      var rows = queryJsonRows(LogicalTopologySql.asus(tableReference(database, "manager_events"), from, end, limit + 1));
      return new LogicalTopology(source, from, end, rows.size() > limit, rows.stream().limit(limit).toList(), null);
    }
    var zeek = queryZeekTopology(database, from, end, limit + 1);
    if ("zeek".equals(source)) {
      return new LogicalTopology(source, from, end, zeek.size() > limit, zeek.stream().limit(limit).toList(), null);
    }

    String table = tableReference(database, "manager_asuswrt_connection_snapshots");
    Map<String, Object> coverage;
    List<Map<String, Object>> connections = List.of();
    try {
      var coverageRows = queryJsonRows(LogicalTopologySql.connectionCoverage(table, from, end));
      coverage = coverageRows.isEmpty() ? Map.of("samples", 0) : coverageRows.getFirst();
      if (coverage.get("samples") instanceof Number samples && samples.longValue() > 0) {
        connections = queryJsonRows(LogicalTopologySql.connections(table, from, end, limit + 1));
      }
    } catch (RestClientResponseException e) {
      if (!e.getResponseBodyAsString().contains("(UNKNOWN_TABLE)")) throw e;
      coverage = Map.of("samples", 0);
    }
    var combined = new ArrayList<Map<String, Object>>();
    combined.addAll(zeek.stream().limit(limit).map(row -> withCaptureSource(row, "zeek")).toList());
    combined.addAll(connections.stream().limit(limit).map(row -> withCaptureSource(row, "connections")).toList());
    combined.sort(Comparator.comparingLong((Map<String, Object> row) -> ((Number) row.get("endMs")).longValue()).reversed());
    return new LogicalTopology(source, from, end, zeek.size() > limit || connections.size() > limit, combined, coverage);
  }

  private List<Map<String, Object>> queryZeekTopology(String database, long from, long until, int limit) {
    try {
      return queryJsonRows(LogicalTopologySql.zeek(tableReference(database, "castrelyx_router_events"), from, until, limit));
    } catch (RestClientResponseException e) {
      if (!e.getResponseBodyAsString().contains("(UNKNOWN_TABLE)")) throw e;
      return queryJsonRows(LogicalTopologySql.canonicalZeek(tableReference(database, "manager_events"), from, until, limit));
    }
  }

  private static Map<String, Object> withCaptureSource(Map<String, Object> row, String source) {
    var tagged = new LinkedHashMap<>(row);
    tagged.put("captureSource", source);
    return tagged;
  }

  public Map<String, Object> queryAgentDashboard(String assetUid) {
    String metricTable = queryTable("manager_metric_samples");
    String stateTable = queryTable("manager_state_snapshots");
    String eventTable = queryTable("manager_events");
    String assetFilter = assetUid == null || assetUid.isBlank() ? "" : "AND asset_uid = " + sqlString(assetUid);
    int stateTypeLimit = assetUid == null || assetUid.isBlank() ? 50 : 500;
    int packageLimit = assetUid == null || assetUid.isBlank() ? 50 : 200;
    int eventLimit = assetUid == null || assetUid.isBlank() ? 20 : 100;
    List<Map<String, Object>> agents = queryJsonRows("""
        SELECT asset_uid, argMax(source_id, observed_at) AS source_id, max(observed_at) AS last_seen_at
        FROM (
          SELECT asset_uid, source_id, observed_at FROM %s WHERE asset_uid != '' AND source_type = 'AGENT' %s %s
          UNION ALL
          SELECT asset_uid, source_id, observed_at FROM %s WHERE asset_uid != '' AND source_type = 'AGENT' %s %s
          UNION ALL
          SELECT asset_uid, source_id, observed_at FROM %s WHERE asset_uid != '' AND source_type = 'AGENT' %s %s
        )
        GROUP BY asset_uid
        ORDER BY last_seen_at DESC
        LIMIT 50
        FORMAT JSONEachRow
        """.formatted(
        metricTable, RECENT_TRANSFORMED_DASHBOARD_FILTER, assetFilter,
        stateTable, RECENT_TRANSFORMED_DASHBOARD_FILTER, assetFilter,
        eventTable, RECENT_TRANSFORMED_DASHBOARD_FILTER, assetFilter));
    Map<String, Object> heartbeat = agentHeartbeat(agents);
    List<Map<String, Object>> collectors = queryJsonRows("""
        SELECT name, count() AS sample_count, max(observed_at) AS last_seen_at
        FROM (
          SELECT
            if(JSONExtractString(labels_json, 'collector') = '', source_type, JSONExtractString(labels_json, 'collector')) AS name,
            observed_at
          FROM %s
          WHERE asset_uid != ''
            %s
            %s
        )
        GROUP BY name
        ORDER BY sample_count DESC, name
        LIMIT 20
        FORMAT JSONEachRow
        """.formatted(metricTable, RECENT_TRANSFORMED_DASHBOARD_FILTER, assetFilter)).stream()
        .map(ClickHouseClient::normalizeDashboardKeys)
        .toList();
    List<Map<String, Object>> metrics = queryCanonicalLatestMetricSamples("INTERVAL 1 HOUR", assetUid).stream()
        .limit(24)
        .map(ClickHouseClient::canonicalMetricRow)
        .toList();
    Map<String, List<Map<String, Object>>> statesByType = queryDashboardStateRowsByType(
        stateTable, assetFilter, stateTypeLimit, packageLimit);
    List<Map<String, Object>> sockets = statesByType.get("socket");
    List<Map<String, Object>> services = statesByType.get("service");
    List<Map<String, Object>> firewalls = statesByType.get("firewall");
    List<Map<String, Object>> interfaces = statesByType.get("interface");
    List<Map<String, Object>> processes = statesByType.get("process");
    List<Map<String, Object>> packages = statesByType.get("package");
    List<Map<String, Object>> events = queryJsonRows("""
        SELECT
          asset_uid,
          source_id,
          event_type,
          severity,
          event_json,
          latest_observed_at AS observed_at
        FROM (
          SELECT
            asset_uid,
            source_id,
            event_type,
            argMax(severity, observed_at) AS severity,
            argMax(event_json, observed_at) AS event_json,
            max(observed_at) AS latest_observed_at
          FROM %s
          WHERE asset_uid != ''
            %s
            %s
          GROUP BY asset_uid, source_id, event_type
        )
        ORDER BY latest_observed_at DESC
        LIMIT %d
        FORMAT JSONEachRow
        """.formatted(eventTable, RECENT_TRANSFORMED_DASHBOARD_FILTER, assetFilter, eventLimit)).stream()
        .map(ClickHouseClient::canonicalEventRow)
        .toList();
    return Map.of(
        "heartbeat", normalizeDashboardKeys(heartbeat),
        "securityPosture", securityPosture(sockets, services, firewalls),
        "agents", agents.stream().map(ClickHouseClient::normalizeDashboardKeys).toList(),
        "collectors", collectors.stream().map(ClickHouseClient::normalizeDashboardKeys).toList(),
        "states", Map.of(
            "sockets", sockets,
            "services", services,
            "firewalls", firewalls,
            "interfaces", interfaces,
            "processes", processes,
            "packages", packages),
        "resources", Map.of("metrics", metrics.stream().map(ClickHouseClient::normalizeDashboardKeys).toList()),
        "events", events.stream().map(ClickHouseClient::normalizeDashboardKeys).toList());
  }

  private static String currentStateInput(String stateTable, String filter) {
    return """
        WITH
          scoped_states AS (
            SELECT asset_uid, source_id, state_type, state_key, state_json, observed_at
            FROM %s
            WHERE asset_uid != ''
              %s
          ),
          complete_full_snapshots AS (
            SELECT
              asset_uid,
              source_id,
              state_type,
              JSONExtractString(state_json, 'snapshot_id') AS snapshot_id,
              max(observed_at) AS full_at
            FROM scoped_states
            WHERE JSONExtractBool(state_json, 'snapshot_full')
              AND JSONExtractString(state_json, 'snapshot_id') != ''
            GROUP BY asset_uid, source_id, state_type, snapshot_id
            HAVING uniqExact(state_key) >= max(JSONExtractUInt(state_json, 'snapshot_item_count'))
          ),
          latest_full AS (
            SELECT asset_uid, source_id, state_type, max(full_at) AS latest_full_at
            FROM complete_full_snapshots
            GROUP BY asset_uid, source_id, state_type
          ),
          eligible_states AS (
            SELECT scoped_states.*
            FROM scoped_states LEFT JOIN latest_full USING (asset_uid, source_id, state_type)
            WHERE observed_at >= coalesce(latest_full_at, toDateTime64(0, 3))
          )
        """.formatted(stateTable, filter);
  }

  public record ServiceState(String assetUid, String key, String name, String displayName,
                             String status, boolean deleted, Instant observedAt) {
    public boolean failed() {
      return !deleted && ("failed".equals(status) || "error".equals(status));
    }

    public boolean recovered() {
      return deleted || List.of("active", "running", "exited", "stopped", "dead", "listening", "started", "ok", "up")
          .contains(status);
    }
  }

  public List<ServiceState> queryServiceStates(String assetUid, boolean failuresOnly) {
    var assetFilter = assetUid == null || assetUid.isBlank() ? "" : " AND asset_uid = " + sqlString(assetUid);
    var input = currentStateInput(queryTable("manager_state_snapshots"),
        "AND source_type = 'AGENT' AND state_type = 'service' AND state_key != ''"
            + " AND observed_at >= now() - INTERVAL 2 HOUR AND observed_at <= now() + INTERVAL 1 MINUTE" + assetFilter);
    var failedFilter = failuresOnly
        ? "WHERE NOT JSONExtractBool(state_json, 'deleted') AND lowerUTF8(trimBoth(JSONExtractString(state_json, 'status'))) IN ('failed', 'error')"
        : "";
    return queryJsonRows(input + """
        SELECT asset_uid, state_key, state_json, latest_at AS observed_at FROM (
          SELECT asset_uid, state_key, argMax(state_json, tuple(observed_at, state_json)) AS state_json,
            max(observed_at) AS latest_at
          FROM eligible_states GROUP BY asset_uid, state_key
        ) %s
        ORDER BY asset_uid, latest_at DESC, state_key
        FORMAT JSONEachRow
        """.formatted(failedFilter)).stream().map(row -> {
          JsonNode service = jsonObject(row.get("state_json"));
          String key = stringValue(row.get("state_key"));
          String name = service.path("name").asText("");
          return new ServiceState(stringValue(row.get("asset_uid")), key, name.isBlank() ? key : name,
              nullableText(service, "display_name"), service.path("status").asText("").strip().toLowerCase(java.util.Locale.ROOT),
              service.path("deleted").asBoolean(), parseInstant(stringValue(row.get("observed_at"))));
        }).toList();
  }

  private Map<String, List<Map<String, Object>>> queryDashboardStateRowsByType(
      String stateTable,
      String assetFilter,
      int stateTypeLimit,
      int packageLimit) {
    String input = currentStateInput(stateTable, "AND state_type IN ('socket', 'service', 'firewall', 'interface', 'process', 'package') "
        + STATE_DASHBOARD_FILTER + " " + assetFilter);
    List<Map<String, Object>> rows = queryJsonRows(input + """
          , current_states AS (
            SELECT
              asset_uid,
              source_id,
              state_type,
              state_key,
              argMax(state_json, observed_at) AS state_json,
              max(observed_at) AS latest_observed_at
            FROM eligible_states
            GROUP BY asset_uid, source_id, state_type, state_key
          ),
          ranked_states AS (
            SELECT
              *,
              row_number() OVER (
                PARTITION BY state_type
                ORDER BY latest_observed_at DESC
              ) AS state_rank
            FROM current_states
            WHERE NOT JSONExtractBool(state_json, 'deleted')
          )
        SELECT
          asset_uid,
          source_id,
          state_type,
          state_key,
          state_json,
          latest_observed_at AS observed_at
        FROM ranked_states
        WHERE state_rank <= if(state_type = 'package', %d, %d)
        ORDER BY latest_observed_at DESC
        FORMAT JSONEachRow
        """.formatted(packageLimit, stateTypeLimit)).stream()
        .map(ClickHouseClient::canonicalStateRow)
        .toList();

    Map<String, List<Map<String, Object>>> rowsByType = new LinkedHashMap<>();
    DASHBOARD_STATE_TYPES.forEach(stateType -> rowsByType.put(stateType, new ArrayList<>()));
    for (Map<String, Object> row : rows) {
      String stateType = stringValue(row.get("stateType"));
      List<Map<String, Object>> typedRows = rowsByType.get(stateType);
      int limit = "package".equals(stateType) ? packageLimit : stateTypeLimit;
      if (typedRows != null && typedRows.size() < limit) {
        typedRows.add(row);
      }
    }
    return rowsByType;
  }

  public List<Map<String, Object>> queryAgentLogEvents(String range, String severity, String assetUid, int limit) {
    return queryAgentLogEvents(range, severity, assetUid, limit, "ALL", "");
  }

  public List<Map<String, Object>> queryAgentLogEvents(String range, String severity, String assetUid, int limit,
      String family, String search) {
    String table = queryTable("manager_events");
    String assetFilter = assetUid == null || assetUid.isBlank() ? "" : "AND asset_uid = " + sqlString(assetUid);
    String zeekEvent = "(JSONExtractString(event_json, 'log_family') = 'zeek' OR startsWith(event_type, 'zeek.'))";
    String familyFilter = switch (family) {
      case "zeek" -> "AND " + zeekEvent;
      case "host" -> "AND source_type = 'AGENT' AND NOT " + zeekEvent;
      default -> "";
    };
    String searchFilter = search.isBlank() ? "" : "AND positionCaseInsensitiveUTF8("
        + "concat(asset_uid, ' ', source_id, ' ', event_type, ' ', severity, ' ', event_json), "
        + sqlString(search) + ") > 0";
    String sql = """
        SELECT * FROM (
          SELECT asset_uid, source_type, source_id, event_type, severity, event_json, observed_at,
            if(source_type = 'SECURITY_ROUTER' AND JSONExtractString(event_json, 'event_id') != '',
              JSONExtractString(event_json, 'event_id'),
              toString(cityHash64(concat(toString(observed_at), event_type, event_json)))) AS log_key
          FROM %s
          WHERE observed_at >= now() - %s
            AND asset_uid != ''
            AND (source_type IN ('AGENT', 'SYSLOG') OR
              (source_type = 'SECURITY_ROUTER' AND JSONExtractString(event_json, 'log_family') = 'zeek'))
            AND JSONExtractString(event_json, 'message') != ''
            %s %s %s %s
          ORDER BY observed_at DESC, source_id DESC, log_key DESC
          LIMIT 1 BY asset_uid, source_type, source_id, log_key
        ) ORDER BY observed_at DESC, source_id DESC, log_key DESC
        LIMIT %d
        FORMAT JSONEachRow
        """.formatted(table, rangeInterval(range), assetFilter, agentLogSeverityFilter(severity),
            familyFilter, searchFilter, agentLogLimit(limit));
    return queryJsonRows(sql).stream()
        .map(ClickHouseClient::canonicalEventRow)
        .map(ClickHouseClient::normalizeDashboardKeys)
        .toList();
  }

  /** Bounded, deduplicated context for on-demand hunt analysis; includes Router security/audit events. */
  public List<Map<String, Object>> querySecurityHuntEvents(String range, String assetUid, int limit) {
    String assetFilter = assetUid == null || assetUid.isBlank() ? "" : "AND asset_uid = " + sqlString(assetUid);
    String sql = """
        SELECT * FROM (
          SELECT asset_uid, source_type, source_id, event_type, severity, event_json, observed_at,
            if(source_type = 'SECURITY_ROUTER' AND JSONExtractString(event_json, 'event_id') != '',
              JSONExtractString(event_json, 'event_id'),
              if(JSONExtractString(event_json, 'dedup_key') != '', JSONExtractString(event_json, 'dedup_key'),
                toString(cityHash64(concat(toString(observed_at), event_type, event_json))))) AS log_key
          FROM %s
          WHERE observed_at >= now() - %s AND observed_at <= now() + INTERVAL 1 MINUTE
            AND asset_uid != '' AND source_type IN ('AGENT', 'SECURITY_ROUTER', 'SYSLOG')
            AND JSONExtractString(event_json, 'message') != '' %s
          ORDER BY observed_at DESC, source_id DESC, log_key DESC
          LIMIT 1 BY asset_uid, source_type, source_id, log_key
        ) ORDER BY observed_at DESC, source_id DESC, log_key DESC
        LIMIT %d FORMAT JSONEachRow
        """.formatted(queryTable("manager_events"), rangeInterval(range),
            assetFilter, Math.min(Math.max(limit, 1), 10001));
    return queryJsonRows(sql).stream().map(ClickHouseClient::canonicalEventRow).toList();
  }

  public Map<String,Object> queryAssetLogEvents(String range, String severity, String assetUid,
      String family, String search, int limit, int offset) {
    String table=queryTable("manager_events");
    String familyFilter="ALL".equals(family) ? "" : "AND JSONExtractString(event_json, 'log_family') = "+sqlString(family);
    String searchFilter=search.isBlank() ? "" : "AND positionCaseInsensitiveUTF8(concat(event_type, ' ', source_id, ' ', event_json), "+sqlString(search)+") > 0";
    String sql="""
        SELECT * FROM (
          SELECT asset_uid, source_type, source_id, event_type, severity, event_json, observed_at,
            if(source_type = 'SECURITY_ROUTER', JSONExtractString(event_json, 'event_id'),
              toString(cityHash64(concat(toString(observed_at), event_type, event_json)))) AS log_key
          FROM %s
          WHERE asset_uid = %s AND source_type IN ('AGENT', 'SECURITY_ROUTER', 'SYSLOG')
            AND observed_at >= now() - %s
            %s %s %s
          ORDER BY observed_at DESC, source_id DESC, log_key DESC
          LIMIT 1 BY source_type, source_id, log_key
        ) ORDER BY observed_at DESC, source_id DESC, log_key DESC
        LIMIT %d OFFSET %d FORMAT JSONEachRow
        """.formatted(table,sqlString(assetUid),rangeInterval(range),agentLogSeverityFilter(severity),familyFilter,searchFilter,
            Math.min(Math.max(limit,1),300)+1,Math.max(offset,0));
    List<Map<String,Object>> rows=queryJsonRows(sql);
    boolean more=rows.size()>limit;
    var items=rows.stream().limit(limit).map(ClickHouseClient::canonicalEventRow).toList();
    List<Map<String,Object>> status=queryJsonRows("""
        SELECT max(JSONExtractString(event_json, 'received_at')) AS last_received_at,
          max(JSONExtractString(event_json, 'stored_at')) AS last_stored_at,
          countIf(source_type IN ('SECURITY_ROUTER', 'SYSLOG')) AS stored_rows
        FROM %s WHERE asset_uid = %s AND observed_at >= now() - INTERVAL 30 DAY
        FORMAT JSONEachRow
        """.formatted(table,sqlString(assetUid)));
    return Map.of("items",items,"hasMore",more,"nextOffset",offset+items.size(),
        "storageAvailable",true,"status", status.isEmpty()?Map.of():normalizeDashboardKeys(status.getFirst()));
  }

  public Map<String, Object> querySnmpDashboard(Long targetId) {
    return Map.of(
        "polls", Map.of("success", 0, "failure", 0),
        "targets", List.of(),
        "interfaces", queryInterfaceTraffic("1h", null));
  }

  private void insertMetrics(List<CanonicalTelemetryRecord> records) {
    if (records.isEmpty()) {
      return;
    }
    String sql = "INSERT INTO " + tableReference(properties.clickhouse().database(), "manager_metric_samples")
        + " (observed_at, asset_uid, source_type, source_id, metric_name, metric_value, unit, labels_json) FORMAT JSONEachRow";
    post(sql, jsonEachRow(records, record -> {
      Map<String, Object> row = baseRow(record);
      row.put("metric_name", record.metricName());
      row.put("metric_value", record.metricValue());
      row.put("unit", record.unit());
      row.put("labels_json", record.labelsJson());
      return row;
    })).toBodilessEntity();
  }

  private void insertStates(List<CanonicalTelemetryRecord> records) {
    if (records.isEmpty()) {
      return;
    }
    String sql = "INSERT INTO " + tableReference(properties.clickhouse().database(), "manager_state_snapshots")
        + " (observed_at, asset_uid, source_type, source_id, state_type, state_key, state_json) FORMAT JSONEachRow";
    post(sql, jsonEachRow(records, record -> {
      Map<String, Object> row = baseRow(record);
      row.put("state_type", record.stateType());
      row.put("state_key", record.stateKey());
      row.put("state_json", record.stateJson());
      return row;
    })).toBodilessEntity();
  }

  private void insertEvents(List<CanonicalTelemetryRecord> records) {
    if (records.isEmpty()) {
      return;
    }
    String sql = "INSERT INTO " + tableReference(properties.clickhouse().database(), "manager_events")
        + " (observed_at, asset_uid, source_type, source_id, event_type, severity, event_json) FORMAT JSONEachRow";
    post(sql, jsonEachRow(records, record -> {
      Map<String, Object> row = baseRow(record);
      row.put("event_type", record.eventType());
      row.put("severity", record.severity());
      row.put("event_json", record.eventJson());
      return row;
    })).toBodilessEntity();
  }

  private static Map<String, Object> baseRow(CanonicalTelemetryRecord record) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("observed_at", formatDateTime64(record.observedAt()));
    row.put("asset_uid", record.assetUid());
    row.put("source_type", record.sourceType());
    row.put("source_id", record.sourceId());
    return row;
  }

  static String formatDateTime64(Instant instant) {
    return CLICKHOUSE_DATE_TIME_OUT.format(instant);
  }

  private static String jsonEachRow(List<CanonicalTelemetryRecord> records, RowMapper mapper) {
    StringBuilder body = new StringBuilder();
    for (CanonicalTelemetryRecord record : records) {
      try {
        body.append(OBJECT_MAPPER.writeValueAsString(mapper.map(record))).append('\n');
      } catch (JsonProcessingException exception) {
        throw new IllegalArgumentException("failed to serialize canonical telemetry row", exception);
      }
    }
    return body.toString();
  }

  private RestClient.ResponseSpec post(String sql, String body) {
    RestClient.RequestBodySpec request = restClient.post()
        .uri(queryEndpoint(sql))
        .header("Content-Type", "text/plain; charset=utf-8");
    authorizationHeader().forEach(value -> request.header(HttpHeaders.AUTHORIZATION, value));
    return request.body(body).retrieve();
  }

  private List<Map<String, Object>> queryJsonRows(String sql) {
    String body = post(sql, "").body(String.class);
    if (body == null || body.isBlank()) {
      return List.of();
    }
    List<Map<String, Object>> rows = new ArrayList<>();
    for (String line : body.split("\\R")) {
      if (line.isBlank()) {
        continue;
      }
      try {
        rows.add(OBJECT_MAPPER.readValue(line, new TypeReference<Map<String, Object>>() {
        }));
      } catch (JsonProcessingException exception) {
        throw new IllegalStateException("invalid ClickHouse dashboard row", exception);
      }
    }
    return rows;
  }

  private URI endpoint() {
    return URI.create(properties.clickhouse().endpointUrl());
  }

  private URI queryEndpoint(String sql) {
    String endpoint = properties.clickhouse().endpointUrl();
    String separator = endpoint.contains("?") ? "&" : "?";
    return URI.create(endpoint + separator + "query=" + URLEncoder.encode(sql, StandardCharsets.UTF_8));
  }

  private List<String> authorizationHeader() {
    String username = properties.clickhouse().username();
    String password = properties.clickhouse().password();
    if (username == null || username.isBlank()) {
      return List.of();
    }
    String token = Base64.getEncoder().encodeToString((username + ":" + (password == null ? "" : password)).getBytes(StandardCharsets.UTF_8));
    return List.of("Basic " + token);
  }

  private static String cursorWhere(String cursorValue) {
    try {
      JsonNode cursor = OBJECT_MAPPER.readTree(cursorValue);
      String observedAt = sqlString(cursor.path("received_at").asText());
      String sourceId = sqlString(cursor.path("source_id").asText());
      String itemKey = sqlString(cursor.path("item_key").asText(""));
      return "(received_at, source_id, ifNull(item_key, '')) > (parseDateTime64BestEffort(" + observedAt + "), "
          + sourceId + ", " + itemKey + ")";
    } catch (JsonProcessingException exception) {
      throw new IllegalArgumentException("invalid telemetry cursor", exception);
    }
  }

  private static String tableReference(String database, String table) {
    validateIdentifier(database, "database");
    validateIdentifier(table, "table");
    return database + "." + table;
  }

  private static void validateIdentifier(String value, String fieldName) {
    if (value == null || !value.matches("[A-Za-z0-9_]+")) {
      throw new IllegalArgumentException("ClickHouse " + fieldName + " must contain only letters, numbers, and underscore");
    }
  }

  private static String sqlString(String value) {
    return "'" + (value == null ? "" : value.replace("\\", "\\\\").replace("'", "''")) + "'";
  }

  static String rangeInterval(String range) {
    return switch (range == null ? "" : range.trim().toLowerCase()) {
      case "15m" -> "INTERVAL 15 MINUTE";
      case "30m" -> "INTERVAL 30 MINUTE";
      case "6h" -> "INTERVAL 6 HOUR";
      case "24h" -> "INTERVAL 24 HOUR";
      default -> "INTERVAL 1 HOUR";
    };
  }

  static String bucketInterval(String range, String bucket) {
    String requested = bucket == null ? "" : bucket.trim().toLowerCase();
    if (!requested.isBlank() && !"auto".equals(requested)) {
      return switch (requested) {
        case "1m" -> "INTERVAL 1 MINUTE";
        case "5m" -> "INTERVAL 5 MINUTE";
        case "15m" -> "INTERVAL 15 MINUTE";
        case "1h" -> "INTERVAL 1 HOUR";
        default -> "INTERVAL 5 MINUTE";
      };
    }
    return switch (range == null ? "" : range.trim().toLowerCase()) {
      case "15m", "30m" -> "INTERVAL 1 MINUTE";
      case "6h" -> "INTERVAL 15 MINUTE";
      case "24h" -> "INTERVAL 1 HOUR";
      default -> "INTERVAL 5 MINUTE";
    };
  }

  static int agentLogLimit(int limit) {
    if (limit <= 0) {
      return 200;
    }
    return Math.min(limit, 1000);
  }

  static String agentLogSeverityFilter(String severity) {
    String normalized = severity == null ? "" : severity.trim().toUpperCase();
    return switch (normalized) {
      case "INFO", "WARNING", "ERROR", "CRITICAL" -> "AND upper(ifNull(severity, '')) = " + sqlString(normalized);
      default -> "";
    };
  }

  static Comparator<MetricSample> sourcePreference() {
    Instant freshAfter = Instant.now().minus(Duration.ofMinutes(10));
    return Comparator.<MetricSample, Boolean>comparing(sample -> sample.sourceObservedAt() != null && sample.sourceObservedAt().isAfter(freshAfter))
        .thenComparing(sample -> "AGENT".equalsIgnoreCase(sample.sourceType()))
        .thenComparing(MetricSample::sourceObservedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
        .thenComparing(sample -> String.valueOf(sample.sourceId()));
  }

  static List<MetricSample> preferMetricSources(List<MetricSample> samples) {
    Map<String, MetricSample> selected = new LinkedHashMap<>();
    Comparator<MetricSample> preference = sourcePreference();
    for (MetricSample sample : samples) {
      String key = metricResourceKey(sample);
      selected.merge(key, sample, (left, right) -> preference.compare(left, right) >= 0 ? left : right);
    }
    return samples.stream().filter(sample -> {
      MetricSample chosen = selected.get(metricResourceKey(sample));
      return java.util.Objects.equals(sample.sourceType(), chosen.sourceType())
          && java.util.Objects.equals(sample.sourceId(), chosen.sourceId());
    }).toList();
  }

  private static String metricResourceKey(MetricSample sample) {
    return sample.assetUid() + "::" + sample.metricName() + "::" + sample.interfaceName()
        + "::" + sample.mountPoint() + "::" + sample.deviceName();
  }

  private static String interfaceKey(TrafficQueryService.InterfaceTraffic row) {
    return row.assetUid() + "::" + row.interfaceName();
  }

  private static String diskIoKey(DiskIo row) {
    return row.assetUid() + "::" + row.deviceName();
  }

  private static String metricSampleKey(MetricSample sample) {
    return sample.assetUid() + "::" + sample.sourceType() + "::" + sample.metricName() + "::"
        + (sample.interfaceName() == null ? "" : sample.interfaceName()) + "::"
        + (sample.mountPoint() == null ? "" : sample.mountPoint()) + "::"
        + (sample.deviceName() == null ? "" : sample.deviceName());
  }

  private static String metricSeriesKey(MetricSample sample) {
    return metricSampleKey(sample) + "::" + sample.observedAt();
  }

  private static Instant parseInstant(String value) {
    if (value == null || value.isBlank()) {
      return Instant.EPOCH;
    }
    try {
      return Instant.parse(value);
    } catch (RuntimeException ignored) {
      return LocalDateTime.parse(value, CLICKHOUSE_DATE_TIME).toInstant(ZoneOffset.UTC);
    }
  }

  private static String nullableText(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value == null || value.isNull() ? null : value.asText();
  }

  private static Map<String, Object> canonicalMetricRow(MetricSample sample) {
    Map<String, Object> metric = new LinkedHashMap<>();
    metric.put("assetUid", sample.assetUid());
    metric.put("sourceType", sample.sourceType());
    metric.put("metricName", sample.metricName());
    metric.put("value", sample.value());
    metric.put("unit", sample.unit());
    metric.put("observedAt", sample.observedAt().toString());
    if (sample.interfaceName() != null && !sample.interfaceName().isBlank()) {
      metric.put("interfaceName", sample.interfaceName());
    }
    if (sample.mountPoint() != null && !sample.mountPoint().isBlank()) {
      metric.put("mountPoint", sample.mountPoint());
    }
    if (sample.deviceName() != null && !sample.deviceName().isBlank()) {
      metric.put("deviceName", sample.deviceName());
    }
    copyPayloadFields(metric, jsonObject(sample.labelsJson()));
    return metric;
  }

  private static Map<String, Object> canonicalStateRow(Map<String, Object> row) {
    Map<String, Object> state = normalizeDashboardKeys(row);
    state.remove("stateJson");
    copyPayloadFields(state, jsonObject(row.get("state_json")));
    return state;
  }

  private static Map<String, Object> canonicalEventRow(Map<String, Object> row) {
    Map<String, Object> event = normalizeDashboardKeys(row);
    event.remove("eventJson");
    JsonNode payload = jsonObject(row.get("event_json"));
    copyPayloadFields(event, payload);
    copyText(event, payload, "event_type", "eventType");
    copyText(event, payload, "severity", "severity");
    copyText(event, payload, "message", "message");
    copyText(event, payload, "source_name", "sourceName");
    copyText(event, payload, "outcome", "outcome");
    return event;
  }

  private static JsonNode jsonObject(Object json) {
    try {
      JsonNode node = OBJECT_MAPPER.readTree(stringValue(json));
      return node == null || node.isNull() || node.isMissingNode() ? OBJECT_MAPPER.createObjectNode() : node;
    } catch (Exception ignored) {
      return OBJECT_MAPPER.createObjectNode();
    }
  }

  private static Map<String, Object> rawMetricRow(Map<String, Object> row) {
    Map<String, Object> metric = normalizeDashboardKeys(row);
    metric.remove("eventJson");
    JsonNode payload = rawPayload(row.get("event_json"));
    String metricName = textOr(payload, "metric_name", stringValue(metric.get("metricName")));
    metric.put("metricName", metricName);
    if (payload.hasNonNull("value")) {
      metric.put("value", payload.path("value").asDouble());
    }
    String unit = nullableText(payload, "unit");
    if (unit != null) {
      metric.put("unit", unit);
    }
    return metric;
  }

  static Map<String, Object> rawStateRow(Map<String, Object> row) {
    Map<String, Object> state = normalizeDashboardKeys(row);
    state.remove("eventJson");
    copyPayloadFields(state, rawPayload(row.get("event_json")));
    return state;
  }

  private static Map<String, Object> rawEventRow(Map<String, Object> row) {
    Map<String, Object> event = normalizeDashboardKeys(row);
    event.remove("eventJson");
    JsonNode payload = rawPayload(row.get("event_json"));
    copyText(event, payload, "event_type", "eventType");
    copyText(event, payload, "severity", "severity");
    copyText(event, payload, "message", "message");
    copyText(event, payload, "source_name", "sourceName");
    copyText(event, payload, "outcome", "outcome");
    try {
      JsonNode root = OBJECT_MAPPER.readTree(stringValue(row.get("event_json")));
      String severity = nullableText(root.path("common"), "severity");
      if (severity != null) {
        event.put("severity", severity);
      }
    } catch (JsonProcessingException ignored) {
      // Keep the summary row even when the raw event payload cannot be parsed.
    }
    return event;
  }

  private static JsonNode rawPayload(Object eventJson) {
    try {
      JsonNode root = OBJECT_MAPPER.readTree(stringValue(eventJson));
      JsonNode payload = root.path("payload");
      if (!payload.isMissingNode() && !payload.isNull()) {
        return payload;
      }
      JsonNode nestedPayload = root.path("additionalAttributes").path("payload");
      if (!nestedPayload.isMissingNode() && !nestedPayload.isNull()) {
        return nestedPayload;
      }
      JsonNode rawLog = root.path("common").path("rawLog");
      if (rawLog.isTextual()) {
        return OBJECT_MAPPER.readTree(rawLog.asText()).path("payload");
      }
    } catch (JsonProcessingException ignored) {
      // Fall through to empty payload.
    }
    return OBJECT_MAPPER.createObjectNode();
  }

  private static void copyPayloadFields(Map<String, Object> target, JsonNode payload) {
    if (payload == null || !payload.isObject()) {
      return;
    }
    payload.fields().forEachRemaining(field -> {
      if (!field.getValue().isNull()) {
        String key = field.getKey().startsWith("payload_")
            ? field.getKey().substring("payload_".length())
            : field.getKey();
        target.put(snakeToCamel(key), OBJECT_MAPPER.convertValue(field.getValue(), Object.class));
      }
    });
  }

  private static void copyText(Map<String, Object> target, JsonNode payload, String sourceField, String targetField) {
    String value = nullableText(payload, sourceField);
    if (value != null && !value.isBlank()) {
      target.put(targetField, value);
    }
  }

  private static Map<String, Object> securityPosture(
      List<Map<String, Object>> sockets,
      List<Map<String, Object>> services,
      List<Map<String, Object>> firewalls) {
    return Map.of(
        "exposedPorts", sockets.stream().filter(ClickHouseClient::isListeningSocket).count(),
        "failedServices", services.stream().filter(ClickHouseClient::isProblemService).count(),
        "firewallDisabled", firewalls.stream().filter(ClickHouseClient::isFirewallDisabled).count());
  }

  private static boolean isListeningSocket(Map<String, Object> row) {
    String direction = stringValue(row.get("direction"));
    String state = stringValue(row.get("state"));
    return "listening".equalsIgnoreCase(direction) || "listen".equalsIgnoreCase(state);
  }

  private static boolean isProblemService(Map<String, Object> row) {
    String status = stringValue(row.get("status"));
    return "failed".equalsIgnoreCase(status) || "error".equalsIgnoreCase(status);
  }

  private static boolean isFirewallDisabled(Map<String, Object> row) {
    Object enabled = row.get("enabled");
    if (enabled instanceof Boolean bool) {
      return !bool;
    }
    return "false".equalsIgnoreCase(stringValue(enabled));
  }

  private static Map<String, Object> agentHeartbeat(List<Map<String, Object>> agents) {
    Instant staleCutoff = Instant.now().minus(Duration.ofMinutes(5));
    int healthy = 0;
    int stale = 0;
    Instant lastSeenAt = null;
    for (Map<String, Object> agent : agents) {
      Object value = agent.get("last_seen_at");
      if (value == null) {
        value = agent.get("lastSeenAt");
      }
      if (value == null) {
        stale++;
        continue;
      }
      Instant seen = parseInstant(String.valueOf(value));
      if (seen.isAfter(staleCutoff)) {
        healthy++;
      } else {
        stale++;
      }
      if (lastSeenAt == null || seen.isAfter(lastSeenAt)) {
        lastSeenAt = seen;
      }
    }
    Map<String, Object> heartbeat = new LinkedHashMap<>();
    heartbeat.put("healthy", healthy);
    heartbeat.put("stale", stale);
    if (lastSeenAt != null) {
      heartbeat.put("last_seen_at", lastSeenAt.toString());
    }
    return heartbeat;
  }

  private static Map<String, Object> normalizeDashboardKeys(Map<String, Object> row) {
    Map<String, Object> normalized = new LinkedHashMap<>();
    row.forEach((key, value) -> normalized.put(snakeToCamel(key), normalizeDashboardValue(key, value)));
    return normalized;
  }

  private static Object normalizeDashboardValue(String key, Object value) {
    if (value instanceof String text && key.endsWith("_at") && !text.isBlank()) {
      return parseInstant(text).toString();
    }
    return value;
  }

  private static String textOr(JsonNode node, String field, String fallback) {
    String value = nullableText(node, field);
    return value == null || value.isBlank() ? fallback : value;
  }

  private static String stringValue(Object value) {
    return value == null ? null : String.valueOf(value);
  }

  private static double doubleValue(Object value) {
    if (value instanceof Number number) {
      return number.doubleValue();
    }
    if (value == null) {
      return 0;
    }
    try {
      return Double.parseDouble(String.valueOf(value));
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }

  private static long longValue(Object value) {
    if (value instanceof Number number) {
      return number.longValue();
    }
    if (value == null) {
      return 0;
    }
    try {
      return Long.parseLong(String.valueOf(value));
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }

  private static String snakeToCamel(String value) {
    StringBuilder result = new StringBuilder();
    boolean upperNext = false;
    for (int index = 0; index < value.length(); index++) {
      char ch = value.charAt(index);
      if (ch == '_') {
        upperNext = true;
      } else if (upperNext) {
        result.append(Character.toUpperCase(ch));
        upperNext = false;
      } else {
        result.append(ch);
      }
    }
    return result.toString();
  }

  @FunctionalInterface
  private interface RowMapper {
    Map<String, Object> map(CanonicalTelemetryRecord record);
  }

  public record RawTelemetryRow(
      Instant receivedAt,
      String sourceId,
      String itemKind,
      String itemType,
      String itemKey,
      String eventJson) {
  }

  public record ObservedAgentSource(
      String sourceId,
      Instant lastSeenAt,
      String identityJson,
      String assetUid,
      boolean conflicted,
      boolean addressConflicted) {
    public ObservedAgentSource(String sourceId, Instant lastSeenAt, String identityJson) {
      this(sourceId, lastSeenAt, identityJson, null, false, false);
    }
    public ObservedAgentSource(String sourceId, Instant lastSeenAt, String identityJson,
        String assetUid, boolean conflicted) {
      this(sourceId, lastSeenAt, identityJson, assetUid, conflicted, false);
    }
  }

  public record ObservedAgentInterface(String sourceId, String assetUid, String adapter,
                                       Instant observedAt, String snapshot, boolean conflicted) {}

  public record DiskIo(
      String assetUid,
      String deviceName,
      double readBps,
      double writeBps,
      double readIops,
      double writeIops,
      double utilizationPct) {
  }

  public record MetricSample(
      String assetUid,
      String sourceType,
      String metricName,
      double value,
      String unit,
      Instant observedAt,
      String interfaceName,
      String mountPoint,
      String deviceName,
      String labelsJson,
      String sourceId,
      Instant sourceObservedAt) {
    public MetricSample(String assetUid, String sourceType, String metricName, double value, String unit,
        Instant observedAt, String interfaceName, String mountPoint, String deviceName, String labelsJson, String sourceId) {
      this(assetUid, sourceType, metricName, value, unit, observedAt, interfaceName, mountPoint, deviceName, labelsJson, sourceId, observedAt);
    }
    public MetricSample(String assetUid, String sourceType, String metricName, double value, String unit,
        Instant observedAt, String interfaceName, String mountPoint, String deviceName, String labelsJson) {
      this(assetUid, sourceType, metricName, value, unit, observedAt, interfaceName, mountPoint, deviceName, labelsJson, sourceType);
    }
  }
}
