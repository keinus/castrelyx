package org.castrelyx.manager.hunt.v2;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A source-local transaction fences refreshes and ties one operational warning to each connectivity outage. */
@Component
public class PriorityFeedState {
  public record Claim(String sourceKey,String token,String etag,String lastModified,boolean hasSnapshot) {}
  private record Status(Instant first, Instant attempted, Instant successful, String token, Instant leaseUntil,
                        boolean hasSnapshot, boolean hasValidator, Long warning) {}
  private static final Pattern SOURCE_KEY = Pattern.compile("[0-9a-f]{64}");
  private static final String UNAVAILABLE = "공개 위협 피드의 정상 수신을 확인하지 못했습니다.";
  private static final String TITLE = "공개 위협 피드 수신 중단";
  private static final PriorityHunt.Intel EMPTY = new PriorityHunt.Intel(List.of(),false,"");
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final ObjectReader reader;
  private final ObjectWriter writer;
  private final Duration pollInterval, outage;

  @Autowired
  PriorityFeedState(JdbcTemplate db,ObjectMapper json,PlatformTransactionManager manager,
      @Value("${manager.hunt.feed-poll-interval-ms:900000}") long pollIntervalMs,
      @Value("${manager.hunt.feed-outage-ms:1800000}") long outageMs) {
    if (pollIntervalMs <= 0 || outageMs <= 0) throw new IllegalArgumentException("피드 조회·중단 시간은 양수여야 합니다.");
    this.db = db;
    tx = new TransactionTemplate(manager);
    var persisted = json.copy().registerModule(new JavaTimeModule());
    reader = persisted.readerFor(PriorityHunt.Intel.class);
    writer = persisted.writerFor(PriorityHunt.Intel.class).without(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    pollInterval = Duration.ofMillis(pollIntervalMs);
    outage = Duration.ofMillis(outageMs);
  }

  PriorityFeedState(JdbcTemplate db,ObjectMapper json,PlatformTransactionManager manager) {
    this(db,json,manager,900000,1800000);
  }

  Claim claim(String sourceKey,Instant at) {
    if (sourceKey == null) return null;
    validateKey(sourceKey);
    Instant now = millis(at);
    return tx.execute(status -> {
      observe(sourceKey,now);
      String token = UUID.randomUUID().toString();
      int won = db.update("""
          update hunt_priority_feed_state set lease_token=?,lease_until=?,last_attempt_at=?,next_poll_at=?
          where source_id=? and next_poll_at<=? and (lease_token is null or lease_until<=?)
          """,token,ts(now.plusSeconds(60)),ts(now),ts(now.plus(pollInterval)),sourceKey,ts(now),ts(now));
      if (won == 0) return null;
      return db.queryForObject("""
          select etag,last_modified,snapshot_json is not null as has_snapshot from hunt_priority_feed_state where source_id=?
          """,(r,i) -> new Claim(sourceKey,token,r.getString("etag"),r.getString("last_modified"),r.getBoolean("has_snapshot")),sourceKey);
    });
  }

  boolean finish(Claim claim,Instant at,PriorityHuntIntel.Refresh refresh) {
    if (claim == null || claim.sourceKey == null || claim.token == null) return false;
    validateKey(claim.sourceKey);
    Instant now = millis(at);
    return Boolean.TRUE.equals(tx.execute(ignored -> {
      Status source = lock(claim.sourceKey);
      if (source == null || !claim.token.equals(source.token) || !now.isBefore(source.leaseUntil)
          || now.isBefore(source.attempted)) return false;
      // A successful response may be the first callback after a Manager outage; persist that interval as well.
      Long warning = staleWarning(claim.sourceKey,source,now);
      boolean valid = refresh.success() && (refresh.unchanged()
          ? source.hasSnapshot && source.hasValidator : refresh.snapshot() != null);
      if (!valid) {
        db.update("""
            update hunt_priority_feed_state set healthy=false,last_error=?,lease_token=null,lease_until=null where source_id=?
            """,safeError(refresh.message()),claim.sourceKey);
        return true;
      }
      if (refresh.unchanged()) {
        db.update("""
            update hunt_priority_feed_state set etag=coalesce(?,etag),last_modified=coalesce(?,last_modified)
            where source_id=?
            """,refresh.etag(),refresh.lastModified(),claim.sourceKey);
      } else {
        db.update("update hunt_priority_feed_state set snapshot_json=?,etag=?,last_modified=? where source_id=?",
            encode(refresh.snapshot()),refresh.etag(),refresh.lastModified(),claim.sourceKey);
      }
      if (warning != null) {
        Timestamp recovered = alertTime(now);
        db.update("""
            update alert_instances set status='RESOLVED',resolved_at=?,last_seen_at=greatest(last_seen_at,?),detail=?
            where id=?
            """,recovered,recovered,"공개 위협 피드의 정상 수신을 확인했습니다. 복구 시각 " + now,warning);
      }
      db.update("""
          update hunt_priority_feed_state set healthy=true,last_success_at=?,last_error=null,lease_token=null,
            lease_until=null,outage_alert_id=null where source_id=?
          """,ts(now),claim.sourceKey);
      return true;
    }));
  }

  void checkStaleness(String sourceKey,Instant at) {
    if (sourceKey == null) return;
    validateKey(sourceKey);
    Instant now = millis(at);
    tx.executeWithoutResult(ignored -> {
      observe(sourceKey,now);
      staleWarning(sourceKey,lock(sourceKey),now);
    });
  }

  /** Hunt reads never wait on the external feed and never extend the freshness of a stored snapshot. */
  PriorityHunt.Intel current(String sourceKey,Instant at) {
    if (sourceKey == null) return EMPTY;
    validateKey(sourceKey);
    Instant now = millis(at);
    try {
      return db.query("""
          select case when healthy=true and last_success_at<=? and last_success_at>? then snapshot_json end as usable,
                 last_error from hunt_priority_feed_state where source_id=?
          """, r -> {
        if (!r.next()) return unavailable(UNAVAILABLE);
        String usable = r.getString("usable");
        if (usable == null) return unavailable(safeError(r.getString("last_error")));
        try {
          PriorityHunt.Intel snapshot = reader.readValue(usable);
          return new PriorityHunt.Intel(List.copyOf(snapshot.indicators()),snapshot.partial(),snapshot.message());
        } catch (JsonProcessingException | NullPointerException invalid) {
          return unavailable("공개 위협 피드의 저장된 지표를 읽지 못했습니다.");
        }
      },ts(now),ts(now.minus(outage)),sourceKey);
    } catch (DataAccessException failure) {
      return unavailable("공개 위협 피드의 수신 상태를 읽지 못했습니다.");
    }
  }

  private void observe(String key, Instant now) {
    db.update("""
        insert into hunt_priority_feed_state(source_id,first_observed_at,next_poll_at) values(?,?,?)
        on duplicate key update source_id=values(source_id)
        """,key,ts(now),ts(now));
  }

  private Status lock(String key) {
    return db.query("""
        select first_observed_at,last_attempt_at,last_success_at,lease_token,lease_until,outage_alert_id,
          snapshot_json is not null as has_snapshot, (etag is not null or last_modified is not null) as has_validator
        from hunt_priority_feed_state where source_id=? for update
        """,r -> r.next() ? new Status(instant(r.getTimestamp("first_observed_at")),instant(r.getTimestamp("last_attempt_at")),
            instant(r.getTimestamp("last_success_at")),r.getString("lease_token"),instant(r.getTimestamp("lease_until")),
            r.getBoolean("has_snapshot"),r.getBoolean("has_validator"),r.getObject("outage_alert_id",Long.class)) : null,key);
  }

  /** Always called while holding the source row lock. The pointer remains set through retries and acknowledgements. */
  private Long staleWarning(String key,Status source,Instant now) {
    Instant since = source.successful == null ? source.first : source.successful;
    Instant threshold = since.plus(outage);
    if (now.isBefore(threshold)) return source.warning;
    db.update("update hunt_priority_feed_state set healthy=false where source_id=? and healthy=true",key);
    if (source.warning != null) {
      db.update("""
          update alert_instances set last_seen_at=greatest(last_seen_at,?),
            status=case when status='RESOLVED' and acknowledged_at is null then 'ACTIVE'
                        when status='RESOLVED' then 'ACKNOWLEDGED' else status end,resolved_at=null
          where id=? and status in ('ACTIVE','ACKNOWLEDGED','RESOLVED')
          """,alertTime(now),source.warning);
      return source.warning;
    }
    var rules = db.queryForList("""
        select id from alert_rules where rule_type='public_feed_unavailable' and enabled=true order by id limit 1
        """,Long.class);
    if (rules.isEmpty()) return null;
    var id = new GeneratedKeyHolder();
    db.update(connection -> {
      var statement = connection.prepareStatement("""
          insert into alert_instances(rule_id,severity,status,title,detail,state_key,first_seen_at,last_seen_at)
          values(?,'WARNING','ACTIVE',?,?,?,?,?)
          """,new String[]{"id"});
      statement.setLong(1,rules.getFirst());
      statement.setString(2,TITLE);
      statement.setString(3,"설정된 시간 동안 공개 위협 피드에서 정상 응답을 받지 못했습니다. "
          + (source.successful == null ? "최초 관측 " : "마지막 정상 수신 ") + since);
      statement.setString(4,"public-feed:" + key);
      statement.setTimestamp(5,alertTime(threshold));
      statement.setTimestamp(6,alertTime(now));
      return statement;
    },id);
    long warning = Objects.requireNonNull(id.getKey()).longValue();
    db.update("update hunt_priority_feed_state set outage_alert_id=? where source_id=?",warning,key);
    return warning;
  }

  private String encode(PriorityHunt.Intel snapshot) {
    try {
      return writer.writeValueAsString(new PriorityHunt.Intel(List.copyOf(snapshot.indicators()),
          snapshot.partial(),snapshot.message()));
    } catch (JsonProcessingException invalid) {
      throw new IllegalArgumentException("공개 위협 피드 지표를 저장할 수 없습니다.",invalid);
    }
  }

  private static void validateKey(String key) {
    if (!SOURCE_KEY.matcher(key).matches()) throw new IllegalArgumentException("공개 피드 식별자가 올바르지 않습니다.");
  }
  private static String safeError(String message) {
    return message == null || message.isBlank() || message.length() > 240 || message.contains("://")
        || message.chars().anyMatch(Character::isISOControl) ? UNAVAILABLE : message;
  }
  private static PriorityHunt.Intel unavailable(String message) { return new PriorityHunt.Intel(List.of(),true,message); }
  private static Instant millis(Instant at) { return at.truncatedTo(ChronoUnit.MILLIS); }
  private static Timestamp ts(Instant at) { return Timestamp.from(at); }
  private static Instant instant(Timestamp at) { return at == null ? null : at.toInstant(); }
  // Shared alert timestamps are second-precision on MariaDB. Threshold comparisons use the millisecond state above.
  private static Timestamp alertTime(Instant at) { return ts(at.truncatedTo(ChronoUnit.SECONDS)); }
}
