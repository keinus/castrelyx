package org.castrelyx.manager.hunt.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.castrelyx.manager.config.ManagerProperties;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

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
  private final TransactionTemplate transaction;
  private final ObjectMapper json;
  private final Clock clock;
  private final URI destination;
  private final String publicBase;
  private final String token;
  private final AtomicBoolean running = new AtomicBoolean();
  private final ExecutorService executor = Executors.newSingleThreadExecutor(
      Thread.ofPlatform().daemon(true).name("incident-webhook").factory());

  IncidentNotificationDispatcher(JdbcTemplate db, ObjectMapper json, Clock clock,
      @Value("${manager.incidents.webhook-url:castrelyx://inbox}") String endpoint,
      @Value("${manager.incidents.webhook-token:}") String token, ManagerProperties properties) {
    this.db = db;
    this.transaction = new TransactionTemplate(new JdbcTransactionManager(Objects.requireNonNull(db.getDataSource())));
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
    Attempt attempt = transaction.execute(tx -> beginDelivery(id));
    if (attempt == null) return;
    Delivery result = post(id, attempt.payload());
    Instant finished = clock.instant();
    if (result.error() == null) {
      db.update("""
          update security_incident_notifications set status='SENT', sent_at=?, last_error=null,
          lease_token=null, lease_until=null where incident_id=? and status='SENDING' and lease_token=?
          """, Timestamp.from(finished), id, attempt.lease());
    } else {
      long delay = Math.min(3600L, 30L << Math.min(7, attempt.number() - 1));
      db.update("""
          update security_incident_notifications set status=?,next_attempt_at=?,last_error=?,
            lease_token=null,lease_until=null where incident_id=? and status='SENDING' and lease_token=?
          """, result.uncertain() ? "UNCERTAIN" : "RETRY", Timestamp.from(finished.plusSeconds(delay)),
          result.error(), id, attempt.lease());
    }
  }

  private record Notice(String alias, String priority, String attribution, int version, String kind,
                        String assetUid, String destinationIp, int flowCount, int evidenceCount) {}
  private record Opening(String status, int attempts, int version, boolean started, String payload) {}
  private record Attempt(int number, String lease, String payload) {}

  private Attempt beginDelivery(String id) {
    // Recheck the incident version under the publication lock order. Native delivery commits in this
    // transaction. For HTTP, committing the send marker is the boundary after which receipt can be unknown.
    var incidents = db.query("""
        select merged_into,current_priority,attribution,assessment_version,detection_kind,
          asset_uid,destination_ip,flow_count,coalesce(evidence_count,flow_count,0) from security_incidents
        where id=? for update
        """, (r,n) -> new Notice(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),r.getString(5),
            r.getString(6),r.getString(7),r.getInt(8),r.getInt(9)), id);
    if (incidents.isEmpty()) return null;
    Notice incident = incidents.getFirst();
    Instant start = clock.instant();
    Timestamp now = Timestamp.from(start);
    var due = db.query("""
        select status,attempts,assessment_version,send_started_at,payload_json from security_incident_notifications
        where incident_id=? and
        """ + DUE + " for update", (r,n) -> new Opening(r.getString(1),r.getInt(2),r.getInt(3),
            r.getTimestamp(4) != null,r.getString(5)), id, now, now);
    if (due.isEmpty()) return null;
    Opening opening = due.getFirst();
    if ("SENDING".equals(opening.status()) && opening.started()) {
      hold(id, "UNCERTAIN", "Delivery lease expired after transmission started");
      return null;
    }
    if (incident.alias() != null) {
      hold(id, "SUPERSEDED", null);
      return null;
    }
    if (!"P1".equals(incident.priority()) || !"CONFIRMED".equals(incident.attribution())
        || incident.assetUid() == null || incident.assetUid().isBlank() || opening.version() != incident.version()) {
      hold(id, "HELD", "Incident assessment changed before delivery");
      return null;
    }
    String payload = opening.payload() == null ? openingPayload(id, incident) : opening.payload();
    if (INBOX.equals(destination)) {
      db.update("""
          update security_incident_notifications set status='INBOX',attempts=attempts+1,payload_json=?,
            sent_at=?,last_error=null,lease_token=null,lease_until=null where incident_id=?
          """, payload, now, id);
      return null;
    }
    String lease = UUID.randomUUID().toString();
    db.update("""
        update security_incident_notifications set status='SENDING',attempts=attempts+1,payload_json=?,
          send_started_at=?,lease_token=?,lease_until=?,last_error=null where incident_id=?
        """, payload, now, lease, Timestamp.from(start.plusSeconds(60)), id);
    return new Attempt(opening.attempts() + 1, lease, payload);
  }

  private void hold(String id, String status, String error) {
    db.update("""
        update security_incident_notifications set status=?,last_error=?,lease_token=null,lease_until=null
        where incident_id=?
        """, status, error, id);
  }

  static void reassess(JdbcTemplate db, String id, boolean confirmed, int version, Timestamp at) {
    db.update("""
        update security_incident_notifications set
          last_error=case when status='SENDING' and send_started_at is not null
            then 'Assessment changed while awaiting delivery receipt' else 'Opening held after reassessment' end,
          status=case when status='SENDING' and send_started_at is not null then 'UNCERTAIN' else 'HELD' end,
          lease_token=null,lease_until=null where incident_id=? and status in ('PENDING','RETRY','SENDING')
        """, id);
    if (confirmed) db.update("""
        update security_incident_notifications set status='PENDING',assessment_version=?,next_attempt_at=?,
          payload_json=null,last_error=null where incident_id=? and status='HELD' and attempts=0 and send_started_at is null
        """, version, at, id);
  }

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
    if ("ACCOUNT_SEQUENCE".equals(notice.kind())) {
      body.put("subjectType", "account");
      body.put("evidenceCount", notice.evidenceCount());
      body.put("text", "[P1] 자산 %s에서 로그인 후 권한 변경 또는 실행과 외부 연결을 확인했습니다. 근거 %d건.\n%s"
          .formatted(notice.assetUid(), notice.evidenceCount(), link));
    } else {
      body.put("destinationIp", notice.destinationIp());
      body.put("flowCount", notice.flowCount());
      body.put("text", "[P1] 자산 %s에서 위협 IP %s에 주기적으로 연결했습니다. 관측된 연결 %d회.\n%s"
          .formatted(notice.assetUid(), notice.destinationIp(), notice.flowCount(), link));
    }
    return body.toString();
  }

  private record Delivery(String error, boolean uncertain) {}

  private Delivery post(String id, String payload) {
    try {
      var request = HttpRequest.newBuilder(destination).timeout(Duration.ofSeconds(8))
          .header("Content-Type", "application/json").header("Idempotency-Key", "incident-opened-" + id)
          .POST(HttpRequest.BodyPublishers.ofString(payload));
      if (!token.isEmpty()) request.header("Authorization", "Bearer " + token);
      var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
      try (var ignored = response.body()) {
        int status = response.statusCode();
        return new Delivery(status >= 200 && status < 300 ? null : "HTTP " + status, false);
      }
    } catch (ConnectException | HttpConnectTimeoutException e) {
      return new Delivery("Webhook connection failed", false);
    } catch (IOException e) {
      return new Delivery("Webhook receipt unknown after transport failure", true);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Delivery("Webhook receipt unknown after interruption", true);
    }
  }
}
