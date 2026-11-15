package org.castrelyx.manager.telemetry;

final class LogicalTopologySql {
  private LogicalTopologySql() {}

  static String zeek(String table, long from, long until, int limit) {
    // Ingestion time is indexed and is independent of a long connection's start time.
    String records = """
        SELECT source_id AS observer, if(item_id = '', cityHash64(event_json)::String, item_id) AS event_id,
               received_at AS stored_at, JSONExtractRaw(event_json, 'payload', 'raw', 'data') AS conn
        FROM %s
        WHERE received_at >= fromUnixTimestamp64Milli(lower_ms)
          AND received_at <= fromUnixTimestamp64Milli(upper_ms) AND item_type = 'zeek.conn'
        """.formatted(table);
    return zeekIntervals(records, from, until, limit);
  }

  static String canonicalZeek(String table, long from, long until, int limit) {
    String records = """
        SELECT source_id AS observer,
               if(JSONExtractString(event_json, 'event_id') = '', cityHash64(event_json)::String,
                  JSONExtractString(event_json, 'event_id')) AS event_id,
               coalesce(parseDateTime64BestEffortOrNull(JSONExtractString(event_json, 'stored_at'), 3, 'UTC'), observed_at) AS stored_at,
               JSONExtractRaw(event_json, 'raw', 'data') AS conn
        FROM %s
        WHERE source_type = 'SECURITY_ROUTER' AND event_type = 'zeek.conn'
          AND observed_at <= fromUnixTimestamp64Milli(upper_ms)
        """.formatted(table);
    return zeekIntervals(records, from, until, limit);
  }

  private static String zeekIntervals(String records, long from, long until, int limit) {
    return """
        WITH %d AS lower_ms, %d AS upper_ms
        SELECT startMs, endMs, sourceIp, destinationIp, sourcePort, destinationPort, protocol, state,
               sourceLocal, destinationLocal, bytesOut, bytesBack, observer, interface
        FROM (
          SELECT accurateCastOrNull(floor(JSONExtractFloat(conn, 'ts') * 1000), 'Int64') AS startMs,
                 startMs + ifNull(accurateCastOrNull(ceil(greatest(0., JSONExtractFloat(conn, 'duration')) * 1000), 'Int64'), 0) AS endMs,
                 JSONExtractString(conn, 'id.orig_h') AS sourceIp,
                 JSONExtractString(conn, 'id.resp_h') AS destinationIp,
                 JSONExtract(conn, 'id.orig_p', 'Nullable(UInt16)') AS sourcePort,
                 JSONExtract(conn, 'id.resp_p', 'Nullable(UInt16)') AS destinationPort,
                 lower(JSONExtractString(conn, 'proto')) AS protocol,
                 JSONExtractString(conn, 'conn_state') AS state,
                 JSONExtract(conn, 'local_orig', 'Nullable(Bool)') AS sourceLocal,
                 JSONExtract(conn, 'local_resp', 'Nullable(Bool)') AS destinationLocal,
                 JSONExtract(conn, 'orig_ip_bytes', 'Nullable(UInt64)') AS bytesOut,
                 JSONExtract(conn, 'resp_ip_bytes', 'Nullable(UInt64)') AS bytesBack,
                 JSONExtractString(conn, 'capture_interface') AS interface,
                 observer, event_id, stored_at
          FROM (%s)
          WHERE stored_at >= fromUnixTimestamp64Milli(lower_ms) AND stored_at <= fromUnixTimestamp64Milli(upper_ms)
        )
        WHERE startMs > 0 AND startMs <= upper_ms AND endMs >= lower_ms AND %s
        ORDER BY endMs DESC, stored_at DESC, observer, event_id
        LIMIT 1 BY observer, event_id
        LIMIT %d
        SETTINGS max_execution_time = 5, max_threads = 2, output_format_json_quote_64bit_integers = 0
        FORMAT JSONEachRow
        """.formatted(from, until, records, validEndpoints(), limit);
  }

  static String asus(String table, long from, long until, int limit) {
    return """
        WITH %d AS lower_ms, %d AS upper_ms, JSONExtractString(event_json, 'message') AS msg
        SELECT toUnixTimestamp64Milli(observed_at) AS startMs, startMs AS endMs,
               extract(msg, '(?:^|[[:space:]])SRC=([^[:space:]]+)') AS sourceIp,
               extract(msg, '(?:^|[[:space:]])DST=([^[:space:]]+)') AS destinationIp,
               accurateCastOrNull(toInt64OrNull(extract(msg, '(?:^|[[:space:]])SPT=([0-9]+)')), 'UInt16') AS sourcePort,
               accurateCastOrNull(toInt64OrNull(extract(msg, '(?:^|[[:space:]])DPT=([0-9]+)')), 'UInt16') AS destinationPort,
               lower(extract(msg, '(?:^|[[:space:]])PROTO=([^[:space:]]+)')) AS protocol,
               'DROP' AS state, source_id AS observer,
               extract(msg, '(?:^|[[:space:]])IN=([^[:space:]]+)') AS interface,
               if(extract(msg, '(?:^|[[:space:]])OUT=([^[:space:]]+)') = '' AND interface != '', true, false) AS routerInput,
               toUInt32OrNull(extract(msg, '(?:^|[[:space:]])LEN=([0-9]+)')) AS packetBytes
        FROM %s
        WHERE source_type = 'SYSLOG' AND event_type = 'syslog.message'
          AND observed_at >= fromUnixTimestamp64Milli(lower_ms) AND observed_at <= fromUnixTimestamp64Milli(upper_ms)
          AND JSONExtractString(event_json, 'provider') = 'asuswrt'
          AND JSONExtractString(event_json, 'program') = 'kernel'
          AND match(msg, '^DROP[[:space:]]') AND %s
        ORDER BY startMs DESC, observer, sourceIp, destinationIp, protocol, sourcePort, destinationPort
        LIMIT %d
        SETTINGS max_execution_time = 5, max_threads = 2, output_format_json_quote_64bit_integers = 0
        FORMAT JSONEachRow
        """.formatted(from, until, table, validEndpoints(), limit);
  }

  static String connectionCoverage(String table, long from, long until) {
    return """
        SELECT countDistinct(observed_at) AS samples,
               toUnixTimestamp64Milli(minOrNull(observed_at)) AS firstMs,
               toUnixTimestamp64Milli(maxOrNull(observed_at)) AS lastMs
        FROM %s WHERE %s
        SETTINGS max_execution_time = 5, max_threads = 2, output_format_json_quote_64bit_integers = 0
        FORMAT JSONEachRow
        """.formatted(table, observedBetween(from, until));
  }

  static String connections(String table, long from, long until, int limit) {
    return """
        SELECT startMs, endMs,
               payloadRow.1 AS sourceIp, payloadRow.2 AS destinationIp,
               payloadRow.3 AS sourcePort, payloadRow.4 AS destinationPort,
               payloadRow.5 AS protocol, payloadRow.6 AS state, payloadRow.7 AS nat,
               payloadRow.8 AS originalDestinationIp, payloadRow.9 AS originalDestinationPort,
               payloadRow.10 AS routerSource, payloadRow.11 AS routerDestination,
               source_id AS observer, observations
        FROM (
          SELECT source_id, flowId, toUnixTimestamp64Milli(min(observed_at)) AS startMs,
                 toUnixTimestamp64Milli(max(observed_at)) AS endMs, countDistinct(observed_at) AS observations,
                 argMax(tuple(sourceIp, destinationIp, sourcePort, destinationPort, protocol, state, nat,
                              originalDestinationIp, originalDestinationPort, routerSource, routerDestination), observed_at) AS payloadRow
          FROM (
            SELECT source_id, observed_at, JSONExtractString(flow, 'id') AS flowId,
                   JSONExtractString(flow, 'sourceIp') AS sourceIp,
                   JSONExtractString(flow, 'destinationIp') AS destinationIp,
                   JSONExtract(flow, 'sourcePort', 'Nullable(UInt16)') AS sourcePort,
                   JSONExtract(flow, 'destinationPort', 'Nullable(UInt16)') AS destinationPort,
                   lower(JSONExtractString(flow, 'protocol')) AS protocol,
                   JSONExtractString(flow, 'state') AS state,
                   JSONExtractString(flow, 'nat') AS nat,
                   JSONExtractString(flow, 'originalDestinationIp') AS originalDestinationIp,
                   JSONExtract(flow, 'originalDestinationPort', 'Nullable(UInt16)') AS originalDestinationPort,
                   JSONExtract(flow, 'routerSource', 'Nullable(Bool)') AS routerSource,
                   JSONExtract(flow, 'routerDestination', 'Nullable(Bool)') AS routerDestination
            FROM (SELECT source_id, observed_at, arrayJoin(JSONExtractArrayRaw(payload)) AS flow
                  FROM %s WHERE %s)
          )
          WHERE flowId != '' AND %s
          GROUP BY source_id, flowId
        )
        ORDER BY endMs DESC, source_id, flowId
        LIMIT %d
        SETTINGS max_execution_time = 5, max_threads = 2, output_format_json_quote_64bit_integers = 0
        FORMAT JSONEachRow
        """.formatted(table, observedBetween(from, until), validEndpoints(), limit);
  }

  private static String observedBetween(long from, long until) {
    return "observed_at >= fromUnixTimestamp64Milli(%d) AND observed_at <= fromUnixTimestamp64Milli(%d)"
        .formatted(from, until);
  }

  private static String validEndpoints() {
    return "(isIPv4String(sourceIp) OR isIPv6String(sourceIp))"
        + " AND (isIPv4String(destinationIp) OR isIPv6String(destinationIp))";
  }
}
