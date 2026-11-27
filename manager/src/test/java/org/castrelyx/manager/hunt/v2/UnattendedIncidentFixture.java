package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.castrelyx.manager.telemetry.CanonicalTelemetrySchema;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;

final class UnattendedIncidentFixture {
  static final String DESTINATION = "93.184.216.34";
  private static final String SOURCE = "10.24.1.8";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final HttpClient HTTP = HttpClient.newHttpClient();
  final String database = "incident_qa_" + UUID.randomUUID().toString().replace("-", "");

  void configure(DynamicPropertyRegistry properties) throws Exception {
    clickHouse("CREATE DATABASE " + database);
    clickHouse(CanonicalTelemetrySchema.createEvents(database));
    properties.add("manager.clickhouse.endpoint-url", () -> System.getenv("HUNT_TEST_CLICKHOUSE_URL"));
    properties.add("manager.clickhouse.database", () -> database);
    properties.add("manager.clickhouse.username", () -> "huntqa");
    properties.add("manager.clickhouse.password", () -> "huntqa-local-only");
  }

  void close() throws Exception {
    clickHouse("DROP DATABASE IF EXISTS " + database);
  }

  void seedIndicatorAndAgentBinding(JdbcTemplate db, Instant first) throws Exception {
    Timestamp binding = Timestamp.from(first.minusSeconds(30));
    db.update("insert into assets(asset_uid,name,asset_type) values('lab-endpoint','QA endpoint','WINDOWS_HOST')");
    db.update("insert into asset_source_bindings(asset_id,source_type,source_id,attributed_since)"
        + " select id,'AGENT','qa-agent',? from assets where asset_uid='lab-endpoint'", binding);
    db.update("insert into hunt_resources(id,kind,owner_id,shared,title,body_json,created_at,updated_at)"
        + " values(?,'indicator',1,true,'QA IOC',?,?,?)", UUID.randomUUID().toString(),
        JSON.writeValueAsString(Map.of("value", DESTINATION, "type", "ip", "confidence", 90, "source", "QA",
            "validFrom", first.toString(), "expiresAt", first.plusSeconds(86400).toString())), binding, binding);
  }

  List<String> flows(Instant first) throws Exception {
    var rows = new ArrayList<String>();
    for (int i = 0; i < 21; i++) {
      rows.add(event(first.plusSeconds(30L * i), "qa-router-asset", "SECURITY_ROUTER", "qa-router", "zeek.conn",
          Map.of("event_id", "wire-" + i, "raw", Map.of("data", Map.of("uid","C" + i, "id.orig_h", SOURCE,
              "id.resp_h", DESTINATION, "id.orig_p", 42000 + i, "id.resp_p", 443,
              "proto", "tcp", "conn_state", "SF", "local_orig", true)))));
    }
    return rows;
  }

  String agentConfirmation(Instant first) throws Exception {
    return event(first.plusSeconds(62), "lab-endpoint", "AGENT", "qa-agent", "process.network",
        Map.of("dedup_key", "agent-record", "event_id", 3, "fields", Map.of("SourceIp", SOURCE,
            "DestinationIp", DESTINATION, "SourcePort", "42002", "DestinationPort", "443", "Protocol", "TCP",
            "Image", "C:\\QA\\worker.exe", "ProcessGuid", "{qa-process}", "Initiated", "true")));
  }

  void insert(List<String> rows) throws Exception {
    clickHouse("INSERT INTO " + database + ".manager_events FORMAT JSONEachRow\n" + String.join("\n", rows));
  }

  long rawRowCount() throws Exception {
    return Long.parseLong(clickHouse("SELECT count() FROM " + database + ".manager_events").strip());
  }

  private static String event(Instant at, String asset, String type, String source, String kind, Map<String,?> payload)
      throws Exception {
    return JSON.writeValueAsString(Map.of("observed_at", at.toEpochMilli(),
        "asset_uid", asset, "source_type", type, "source_id", source, "event_type", kind,
        "event_json", JSON.writeValueAsString(payload)));
  }

  private static String clickHouse(String statement) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(System.getenv("HUNT_TEST_CLICKHOUSE_URL")))
        .timeout(Duration.ofSeconds(30)).header("X-ClickHouse-User","huntqa")
        .header("X-ClickHouse-Key","huntqa-local-only").POST(HttpRequest.BodyPublishers.ofString(statement)).build();
    var reply = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
    return reply.body();
  }
}
