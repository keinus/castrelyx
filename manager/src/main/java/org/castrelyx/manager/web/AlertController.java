package org.castrelyx.manager.web;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.castrelyx.manager.alert.AlertInstance;
import org.castrelyx.manager.alert.AlertRule;
import org.castrelyx.manager.alert.AlertStatus;
import org.castrelyx.manager.alert.ServiceFailureAlerts;
import org.castrelyx.manager.alert.Severity;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class AlertController {
  private final JdbcTemplate jdbcTemplate;

  public AlertController(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  @GetMapping("/api/alerts")
  public List<AlertInstance> alerts() {
    return jdbcTemplate.query(
        """
        select id, rule_id, asset_id, severity, status, title, detail, state_key, first_seen_at, last_seen_at,
               acknowledged_at, resolved_at
        from alert_instances
        order by last_seen_at desc
        """,
        AlertController::alert);
  }

  @PostMapping("/api/alerts/{id}/acknowledge")
  public AlertInstance acknowledge(@PathVariable long id) {
    String key = alertStateKey(id);
    boolean feed = key.startsWith("public-feed:");
    if (feed || key.startsWith(ServiceFailureAlerts.KEY_PREFIX)) {
      jdbcTemplate.update(
          "update alert_instances set status = 'ACKNOWLEDGED', acknowledged_at = ? where id = ? and status = 'ACTIVE'",
          Timestamp.from(Instant.now()), id);
      AlertInstance current = alert(id);
      if (current.status() == AlertStatus.ACKNOWLEDGED) return current;
      throw new ResponseStatusException(HttpStatus.CONFLICT, feed
          ? "공개 피드 경보는 수신 중단 중에만 확인할 수 있습니다."
          : "진행 중인 서비스 실패 알림만 확인할 수 있습니다.");
    }
    if (jdbcTemplate.update(
            "update alert_instances set status = 'ACKNOWLEDGED', acknowledged_at = ? where id = ? and status <> 'MERGED'",
            Timestamp.from(Instant.now()),
            id)
        == 0) throw new IllegalStateException("병합된 알림은 원래 episode에서 확인하세요.");
    return alert(id);
  }

  @PostMapping("/api/alerts/{id}/resolve")
  public AlertInstance resolve(@PathVariable long id) {
    String key = alertStateKey(id);
    if (key.startsWith("public-feed:")) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "공개 피드 경보는 정상 수신 시 자동으로 복구됩니다.");
    }
    if (key.startsWith(ServiceFailureAlerts.KEY_PREFIX)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "수집된 서비스 상태가 바뀌면 자동으로 해결됩니다.");
    }
    if (jdbcTemplate.update(
            "update alert_instances set status = 'RESOLVED', resolved_at = ? where id = ? and status <> 'MERGED'",
            Timestamp.from(Instant.now()),
            id)
        == 0) throw new IllegalStateException("병합된 알림은 원래 episode에서 확인하세요.");
    return alert(id);
  }

  @GetMapping("/api/alert-rules")
  public List<AlertRule> rules() {
    return jdbcTemplate.query(
        """
        select id, name, rule_type, severity, expression_json, enabled
        from alert_rules
        order by id
        """,
        AlertController::rule);
  }

  @PutMapping("/api/alert-rules/{id}")
  public AlertRule updateRule(@PathVariable long id, @RequestBody AlertRule request) {
    jdbcTemplate.update(
        """
        update alert_rules
        set name = ?, severity = ?, expression_json = ?, enabled = ?
        where id = ?
        """,
        request.name(),
        request.severity().name(),
        request.expressionJson(),
        request.enabled(),
        id);
    return rule(id);
  }

  private AlertInstance alert(long id) {
    return jdbcTemplate.queryForObject(
        """
        select id, rule_id, asset_id, severity, status, title, detail, state_key, first_seen_at, last_seen_at,
               acknowledged_at, resolved_at
        from alert_instances
        where id = ?
        """,
        AlertController::alert,
        id);
  }

  private String alertStateKey(long id) {
    return jdbcTemplate.query("select state_key from alert_instances where id = ?", rs -> {
      if (!rs.next()) return "";
      String key = rs.getString("state_key");
      return key == null ? "" : key;
    }, id);
  }

  private AlertRule rule(long id) {
    return jdbcTemplate.queryForObject(
        """
        select id, name, rule_type, severity, expression_json, enabled
        from alert_rules
        where id = ?
        """,
        AlertController::rule,
        id);
  }

  private static AlertInstance alert(ResultSet rs, int rowNum) throws SQLException {
    long assetId = rs.getLong("asset_id");
    boolean missingAsset = rs.wasNull();
    return new AlertInstance(
        rs.getLong("id"),
        rs.getLong("rule_id"),
        missingAsset ? null : assetId,
        Severity.valueOf(rs.getString("severity")),
        AlertStatus.valueOf(rs.getString("status")),
        rs.getString("title"),
        rs.getString("detail"),
        rs.getString("state_key"),
        instant(rs.getTimestamp("first_seen_at")),
        instant(rs.getTimestamp("last_seen_at")),
        instant(rs.getTimestamp("acknowledged_at")),
        instant(rs.getTimestamp("resolved_at")));
  }

  private static AlertRule rule(ResultSet rs, int rowNum) throws SQLException {
    return new AlertRule(
        rs.getLong("id"),
        rs.getString("name"),
        rs.getString("rule_type"),
        Severity.valueOf(rs.getString("severity")),
        rs.getString("expression_json"),
        rs.getBoolean("enabled"));
  }

  private static Instant instant(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toInstant();
  }
}
