package org.castrelyx.manager.hunt.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.castrelyx.manager.config.ManagerProperties;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class IncidentNotificationDispatcher {
  private static final URI INBOX = URI.create("castrelyx://inbox");
  private static final String DUE = """
      ((status in ('PENDING','RETRY') and next_attempt_at <= ?)
       or (status='SENDING' and lease_until <= ?))
      """;
  private static final HttpClient HTTP = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
  private final JdbcTemplate db;
  private final ObjectMapper json;
  private final Clock clock;
  private final URI destination;
  private final String publicBase;
  private final String token;
  private final AtomicBoolean running = new AtomicBoolean();
  private final ExecutorService executor = Executors.newSingleThreadExecutor(
      Thread.ofPlatform().daemon(true).name("incident-webhook").factory());

  IncidentNotificationDispatcher(JdbcTemplate db, ObjectMapper json, Clock clock,
      @Value("${manager.incidents.webhook-url:}") String endpoint,
      @Value("${manager.incidents.webhook-token:}") String token, ManagerProperties properties) {
    this.db = db;
    this.json = json;
    this.clock = clock;
    this.destination = destination(endpoint);
    this.publicBase = publicBase(properties.publicBaseUrl());
    if (token.chars().anyMatch(c -> c < 33 || c > 126))
      throw new IllegalArgumentException("Invalid incident webhook bearer credential");
    this.token = token;
  }

  private static URI destination(String endpoint) {
    if (endpoint.isBlank()) return null;
    if (INBOX.toString().equals(endpoint)) return INBOX;
    try {
      URI uri = new URI(endpoint.trim());
      if (uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawFragment() == null
          && uri.getPort() != 0 && uri.getPort() <= 65535) {
        boolean loopback = Set.of("localhost", "127.0.0.1", "[::1]", "[0:0:0:0:0:0:0:1]")
            .contains(uri.getHost().toLowerCase(Locale.ROOT));
        if ("https".equalsIgnoreCase(uri.getScheme()) || loopback && "http".equalsIgnoreCase(uri.getScheme()))
          return uri;
      }
    } catch (URISyntaxException ignored) {
      // The configured URL can contain credentials in its path or query.
    }
    throw new IllegalArgumentException("Invalid incident notification destination. Use castrelyx://inbox, HTTPS or local loopback HTTP");
  }

  public boolean configured() { return destination != null; }

  String channel() {
    if (destination == null) return "NONE";
    return INBOX.equals(destination) ? "CASTRELYX" : "WEBHOOK";
  }

  private static String publicBase(String value) {
    if (value == null || value.isBlank()) return null;
    try {
      URI base = new URI(value.trim());
      if (base.getHost() != null && base.getRawUserInfo() == null && base.getRawQuery() == null
          && base.getRawFragment() == null && ("https".equalsIgnoreCase(base.getScheme())
              || "http".equalsIgnoreCase(base.getScheme())))
        return base.toASCIIString().replaceFirst("/+$", "");
    } catch (URISyntaxException ignored) {
      // A relative console link remains available.
    }
    return null;
  }

  @Scheduled(fixedDelayString = "${manager.incidents.dispatch-interval-ms:10000}",
      initialDelayString = "${manager.incidents.dispatch-initial-delay-ms:10000}")
  public void tick() {
    if (!configured() || !running.compareAndSet(false, true)) return;
    executor.execute(() -> {
      try { dispatch(); }
      catch (RuntimeException failure) {
        LoggerFactory.getLogger(getClass()).warn("Incident notification dispatch could not complete");
      } finally { running.set(false); }
    });
  }

  @PreDestroy void stop() { executor.shutdownNow(); }

  public void dispatch() {
    if (!configured()) return;
    Timestamp now = Timestamp.from(clock.instant());
    List<String> due = db.queryForList("select incident_id from security_incident_notifications where " + DUE
        + " order by next_attempt_at, incident_id limit 12", String.class, now, now);
    for (String id : due) {
      if (Thread.currentThread().isInterrupted()) return;
      claimAndDeliver(id);
    }
  }

  private void claimAndDeliver(String id) {
    String lease = UUID.randomUUID().toString();
    Instant start = clock.instant();
    Timestamp now = Timestamp.from(start);
    int won = db.update("""
        update security_incident_notifications set status='SENDING', attempts=attempts+1, lease_token=?, lease_until=?
        where incident_id=? and
        """ + DUE, lease, Timestamp.from(start.plusSeconds(60)), id, now, now);
    if (won == 0) return;
    var rows = db.query("""
        select n.attempts, n.payload_json, i.asset_uid, i.destination_ip, i.flow_count from security_incident_notifications n
        join security_incidents i on i.id=n.incident_id
        where n.incident_id=? and n.status='SENDING' and n.lease_token=? and i.merged_into is null
        """, (r, row) -> new Notice(r.getInt("attempts"), r.getString("payload_json"),
            r.getString("asset_uid"), r.getString("destination_ip"), r.getInt("flow_count")),
        id, lease);
    if (rows.isEmpty()) {
      db.update("""
          update security_incident_notifications set status='SUPERSEDED', lease_token=null, lease_until=null,
          last_error=null where incident_id=? and status='SENDING' and lease_token=?
          """, id, lease);
      return;
    }
    Notice notice = rows.getFirst();
    String payload = notice.payload() == null ? openingPayload(id, notice) : notice.payload();
    if (INBOX.equals(destination)) {
      // The receipt and its immutable opening payload become visible together, only for the current root and owner.
      db.update("""
          update security_incident_notifications set status='INBOX',payload_json=?,sent_at=?,last_error=null,
            lease_token=null,lease_until=null
          where incident_id=? and status='SENDING' and lease_token=?
            and exists (select 1 from security_incidents where id=? and merged_into is null)
          """, payload, Timestamp.from(clock.instant()), id, lease, id);
      return;
    }
    if (notice.payload() == null) {
      // Persist before HTTP so an ambiguous remote acknowledgement can retry the exact same request.
      if (db.update("""
          update security_incident_notifications set payload_json=?
          where incident_id=? and status='SENDING' and lease_token=? and payload_json is null
          """, payload, id, lease) == 0) return;
    }
    String failure = post(id, payload);
    Instant finished = clock.instant();
    if (failure == null) {
      db.update("""
          update security_incident_notifications set status='SENT', sent_at=?, last_error=null,
          lease_token=null, lease_until=null where incident_id=? and status='SENDING' and lease_token=?
          """, Timestamp.from(finished), id, lease);
    } else {
      long delay = Math.min(3600L, 30L << Math.min(7, notice.attempts() - 1));
      db.update("""
          update security_incident_notifications set status='RETRY', next_attempt_at=?, last_error=?,
          lease_token=null, lease_until=null where incident_id=? and status='SENDING' and lease_token=?
          """, Timestamp.from(finished.plusSeconds(delay)), failure, id, lease);
    }
  }

  private record Notice(int attempts, String payload, String assetUid, String destinationIp, int flowCount) {}

  private String openingPayload(String id, Notice notice) {
    var body = json.createObjectNode();
    body.put("event", "security_incident.opened");
    body.put("priority", "P1");
    body.put("incidentId", id);
    String link = "/#incident/" + id;
    body.put("link", link);
    if (publicBase != null) {
      link = publicBase + link;
      body.put("incidentUrl", link);
    }
    body.put("assetUid", notice.assetUid());
    body.put("destinationIp", notice.destinationIp());
    body.put("flowCount", notice.flowCount());
    body.put("text", "[P1] 자산 %s에서 위협 IP %s에 주기적으로 연결했습니다. 관측된 연결 %d회.\n%s"
        .formatted(notice.assetUid(), notice.destinationIp(), notice.flowCount(), link));
    return body.toString();
  }

  private String post(String id, String payload) {
    try {
      var request = HttpRequest.newBuilder(destination).timeout(Duration.ofSeconds(8))
          .header("Content-Type", "application/json").header("Idempotency-Key", "incident-opened-" + id)
          .POST(HttpRequest.BodyPublishers.ofString(payload));
      if (!token.isEmpty()) request.header("Authorization", "Bearer " + token);
      var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
      try (var ignored = response.body()) {
        int status = response.statusCode();
        return status >= 200 && status < 300 ? null : "HTTP " + status;
      }
    } catch (IOException e) {
      return "Webhook transport failed";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "Webhook delivery interrupted";
    }
  }
}
