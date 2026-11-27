package org.castrelyx.manager.alert;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.castrelyx.manager.telemetry.ClickHouseClient;
import org.castrelyx.manager.telemetry.ClickHouseClient.ServiceState;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class ServiceFailureAlerts {
  static final String RULE_TYPE = "service_failure";
  public static final String KEY_PREFIX = "service-failure:";

  private final JdbcTemplate db;
  private final ClickHouseClient clickHouse;
  private final TransactionTemplate tx;

  public ServiceFailureAlerts(JdbcTemplate db, ClickHouseClient clickHouse, PlatformTransactionManager transactionManager) {
    this.db = db;
    this.clickHouse = clickHouse;
    this.tx = new TransactionTemplate(transactionManager);
  }

  @Scheduled(initialDelay = 15000, fixedDelay = 60000)
  public void refresh() {
    List<ServiceState> states = clickHouse.queryServiceStates(null, false);
    if (!states.isEmpty()) {
      tx.executeWithoutResult(ignored -> reconcile(states));
    }
  }

  private void reconcile(List<ServiceState> states) {
    // Serialize refreshes that might read the same ClickHouse snapshot on different instances.
    var rule = db.query("""
        select id, severity from alert_rules where rule_type = ? and enabled = true order by id limit 1 for update
        """, rs -> rs.next() ? new Rule(rs.getLong("id"), rs.getString("severity")) : null, RULE_TYPE);
    if (rule == null) return;

    Map<String, AssetRef> assets = new HashMap<>();
    db.query("select id, asset_uid, name from assets", rs -> {
      assets.put(rs.getString("asset_uid"), new AssetRef(rs.getLong("id"), rs.getString("name")));
    });
    Map<ServiceKey, AlertRecord> alerts = new HashMap<>();
    db.query("""
        select id, asset_id, state_key, status, last_seen_at, resolved_at from alert_instances
        where id in (select max(id) from alert_instances where rule_id = ? group by asset_id, state_key)
        """, rs -> {
          Timestamp resolved = rs.getTimestamp("resolved_at");
          alerts.put(new ServiceKey(rs.getLong("asset_id"), rs.getString("state_key")),
              new AlertRecord(rs.getLong("id"), rs.getString("status"), rs.getTimestamp("last_seen_at").toInstant(),
                  resolved == null ? null : resolved.toInstant()));
        }, rule.id());

    for (ServiceState state : states) {
      AssetRef asset = assets.get(state.assetUid());
      if (asset == null || !state.failed() && !state.recovered()) continue;
      String key = stateKey(state.key());
      AlertRecord existing = alerts.get(new ServiceKey(asset.id(), key));
      Instant observed = state.observedAt().truncatedTo(ChronoUnit.SECONDS);
      if (existing != null && (!observed.isAfter(existing.lastSeen())
          || existing.resolvedAt() != null && !observed.isAfter(existing.resolvedAt()))) continue;
      Timestamp at = Timestamp.from(observed);
      if (state.failed()) {
        String title = asset.name() + " · " + state.name();
        if (title.codePointCount(0, title.length()) > 300) {
          title = title.substring(0, title.offsetByCodePoints(0, 299)) + "…";
        }
        String detail = state.name() + "의 수집 상태가 " + state.status() + "입니다.";
        if (existing == null || "RESOLVED".equals(existing.status())) {
          db.update("""
              insert into alert_instances(rule_id, asset_id, severity, status, title, detail, state_key, first_seen_at, last_seen_at)
              values (?, ?, ?, 'ACTIVE', ?, ?, ?, ?, ?)
              """, rule.id(), asset.id(), rule.severity(), title, detail, key, at, at);
        } else {
          db.update("""
              update alert_instances set severity = ?, title = ?, detail = ?, last_seen_at = ? where id = ?
              and status in ('ACTIVE', 'ACKNOWLEDGED')
              """, rule.severity(), title, detail, at, existing.id());
        }
      } else if (existing != null) {
        db.update("""
            update alert_instances set status = 'RESOLVED', resolved_at = ?, detail = ?
            where id = ? and status in ('ACTIVE', 'ACKNOWLEDGED')
            """, at, state.name() + (state.deleted() ? "이 서비스 목록에서 제거됐습니다." : "의 변경된 상태 " + state.status() + "을 수집했습니다."),
            existing.id());
      }
    }
  }

  private static String stateKey(String name) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));
      return KEY_PREFIX + HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private record Rule(long id, String severity) {}
  private record AssetRef(long id, String name) {}
  private record ServiceKey(long assetId, String key) {}
  private record AlertRecord(long id, String status, Instant lastSeen, Instant resolvedAt) {}
}
