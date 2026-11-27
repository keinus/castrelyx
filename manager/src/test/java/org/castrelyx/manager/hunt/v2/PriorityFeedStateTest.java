package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class PriorityFeedStateTest {
  private static final String KEY = "a".repeat(64), OTHER = "b".repeat(64);
  private static final Instant START = Instant.parse("2026-11-22T06:00:00.789Z");
  private static final String MODIFIED = "Sun, 22 Nov 2026 05:59:00 GMT";
  private final DriverManagerDataSource source = new DriverManagerDataSource(
      "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000","sa","");
  private final JdbcTemplate db = new JdbcTemplate(source);
  private final ObjectMapper json = new ObjectMapper();
  private PriorityFeedState state;

  @BeforeEach void prepare() {
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__Initial_manager_schema.sql"),
        new ClassPathResource("db/migration/V22__Priority_feed_state.sql")).execute(source);
    state = restart();
  }

  private PriorityFeedState restart() {
    return new PriorityFeedState(db,json,new DataSourceTransactionManager(source));
  }

  @Test void anAcknowledgedStartupOutageHasOneIdAndRecursOnlyAfterVerifiedRecovery() {
    state.checkStaleness(KEY,START);
    assertThat(state.current(KEY,START).partial()).isTrue();
    state.checkStaleness(KEY,START.plusSeconds(1800).minusMillis(1));
    assertThat(rows()).isEmpty();
    var due = START.plusSeconds(1800);
    state.checkStaleness(KEY,due);
    long id = onlyId();
    var alert = alert(id);
    assertThat(alert).containsEntry("STATE_KEY","public-feed:"+KEY).containsEntry("SEVERITY","WARNING")
        .containsEntry("STATUS","ACTIVE").containsEntry("ASSET_ID",null);
    assertThat(time(alert,"FIRST_SEEN_AT")).isEqualTo(seconds(due));
    db.update("update alert_instances set status='ACKNOWLEDGED',acknowledged_at=? where id=?",ts(due),id);
    restart().checkStaleness(KEY,due.plusSeconds(10));
    assertThat(alert(id)).containsEntry("STATUS","ACKNOWLEDGED");
    // Repair a legacy/manual closure on the pointed-to row while the source is still offline.
    db.update("update alert_instances set status='RESOLVED',resolved_at=? where id=?",ts(due),id);
    restart().checkStaleness(KEY,due.plusSeconds(20));
    assertThat(alert(id)).containsEntry("STATUS","ACKNOWLEDGED").containsEntry("RESOLVED_AT",null);
    var recovered = due.plusSeconds(35);
    assertThat(state.finish(state.claim(KEY,recovered),recovered,full(snapshot("a"),"\"v1\""))).isTrue();
    assertThat(onlyId()).isEqualTo(id);
    assertThat(alert(id)).containsEntry("STATUS","RESOLVED");
    assertThat(time(alert(id),"RESOLVED_AT")).isEqualTo(seconds(recovered));
    assertThat(time(alert(id),"ACKNOWLEDGED_AT")).isNotNull();
    state.checkStaleness(KEY,recovered.plusSeconds(1800));
    assertThat(rows()).hasSize(2).contains(id);
    assertThat(alert(id)).containsEntry("STATUS","RESOLVED");
    assertThat(alert(rows().getLast())).containsEntry("STATUS","ACTIVE").containsEntry("STATE_KEY","public-feed:"+KEY);
  }

  @Test void persistedValidatorsCanRecoverACompleteSnapshotWithoutUsingItDuringFailure() {
    var initial = state.claim(KEY,START);
    assertThat(initial.hasSnapshot()).isFalse();
    assertThat(initial.etag()).isNull();
    var first = snapshot("a");
    assertThat(state.finish(initial,START.plusSeconds(1),full(first,"\"v1\""))).isTrue();
    assertThat(restart().current(KEY,START.plusSeconds(60))).isEqualTo(first);
    assertThat(restart().claim(KEY,START.plusSeconds(900).minusMillis(1))).isNull();
    var second = restart().claim(KEY,START.plusSeconds(900));
    assertThat(second.hasSnapshot()).isTrue();
    assertThat(second.etag()).isEqualTo("\"v1\"");
    assertThat(second.lastModified()).isEqualTo(MODIFIED);
    assertThat(restart().finish(second,START.plusSeconds(901),failure())).isTrue();
    var inactive = restart().current(KEY,START.plusSeconds(902));
    assertThat(inactive.partial()).isTrue();
    assertThat(inactive.indicators()).isEmpty();
    var third = restart().claim(KEY,START.plusSeconds(1800));
    assertThat(third.hasSnapshot()).isTrue();
    assertThat(third.etag()).isEqualTo("\"v1\"");
    assertThat(restart().finish(third,START.plusSeconds(1801),unchanged("\"v1\""))).isTrue();
    assertThat(restart().current(KEY,START.plusSeconds(1810))).isEqualTo(first);
    assertThat(alert(onlyId())).containsEntry("STATUS","RESOLVED");
    var fourth = state.claim(KEY,START.plusSeconds(2700));
    assertThat(state.finish(fourth,START.plusSeconds(2701),full(snapshot("b"),null))).isTrue();
    assertThat(state.current(KEY,START.plusSeconds(2702))).isEqualTo(snapshot("b"));
    assertThat(state.claim(KEY,START.plusSeconds(3600)).etag()).isNull();
  }

  @Test void aMissedThresholdDuringManagerDowntimeIsPersistedBeforeTheSuccessfulResponse() {
    assertThat(state.finish(state.claim(KEY,START),START,full(snapshot("a"),"\"a\""))).isTrue();
    var at15 = START.plusSeconds(900);
    assertThat(state.finish(state.claim(KEY,at15),at15,unchanged("\"a\""))).isTrue();
    assertThat(rows()).isEmpty();
    assertThat(restart().current(KEY,at15.plusSeconds(1800)).indicators()).isEmpty();
    var back = at15.plusSeconds(2400);
    assertThat(restart().finish(restart().claim(KEY,back),back,full(snapshot("b"),null))).isTrue();
    var old = alert(onlyId());
    assertThat(old).containsEntry("STATUS","RESOLVED");
    assertThat(time(old,"FIRST_SEEN_AT")).isEqualTo(seconds(at15.plusSeconds(1800)));
    assertThat(time(old,"RESOLVED_AT")).isEqualTo(seconds(back));
    assertThat(restart().current(KEY,back)).isEqualTo(snapshot("b"));
  }

  @Test void competingWorkersAreFencedAndStalenessTicksCanRunDuringAnInFlightFetch() throws Exception {
    try (var pool = Executors.newFixedThreadPool(8)) {
      var start = new CountDownLatch(1);
      var claims = new ArrayList<Future<PriorityFeedState.Claim>>();
      for (int i=0;i<8;i++) claims.add(pool.submit(() -> { start.await(); return restart().claim(KEY,START); }));
      start.countDown();
      var winners = new ArrayList<PriorityFeedState.Claim>();
      for (var future : claims) {
        var claim = future.get(15,TimeUnit.SECONDS);
        if (claim != null) winners.add(claim);
      }
      assertThat(winners).hasSize(1);
      var abandoned = winners.getFirst();
      assertThat(state.finish(abandoned,START.plusSeconds(60),full(snapshot("stale"),null))).isFalse();
      var due = START.plusSeconds(1800);
      var replacement = restart().claim(KEY,due);
      assertThat(replacement.token()).isNotEqualTo(abandoned.token());
      var checks = new ArrayList<Future<?>>();
      for (int i=0;i<8;i++) checks.add(pool.submit(() -> { restart().checkStaleness(KEY,due); }));
      for (var check : checks) check.get(15,TimeUnit.SECONDS);
      long id = onlyId();
      assertThat(state.finish(abandoned,due.plusSeconds(1),full(snapshot("stale"),null))).isFalse();
      assertThat(alert(id)).containsEntry("STATUS","ACTIVE");
      assertThat(restart().finish(replacement,due.plusSeconds(2),full(snapshot("winner"),null))).isTrue();
      assertThat(state.finish(replacement,due.plusSeconds(3),failure())).isFalse();
      assertThat(onlyId()).isEqualTo(id);
      assertThat(alert(id)).containsEntry("STATUS","RESOLVED");
      assertThat(state.current(KEY,due.plusSeconds(4))).isEqualTo(snapshot("winner"));
    }
  }

  @Test void anUnconfiguredFeedOrAnotherProvidersSuccessCannotOpenOrClearThisWarning() {
    state.checkStaleness(null,START);
    assertThat(state.claim(null,START)).isNull();
    assertThat(db.queryForObject("select count(*) from hunt_priority_feed_state",Integer.class)).isZero();
    assertThatThrownBy(() -> state.claim("https://feed.example/?secret=private",START))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(state.finish(state.claim(KEY,START),START,unchanged("\"unsolicited\""))).isTrue();
    assertThat(state.current(KEY,START).partial()).isTrue();
    state.checkStaleness(KEY,START.plusSeconds(1800));
    var other = state.claim(OTHER,START.plusSeconds(1801));
    assertThat(state.finish(other,START.plusSeconds(1801),full(snapshot("other"),null))).isTrue();
    assertThat(alert(onlyId())).containsEntry("STATUS","ACTIVE").containsEntry("STATE_KEY","public-feed:"+KEY);
    assertThat(state.current(KEY,START.plusSeconds(1802)).indicators()).isEmpty();
  }

  private static PriorityHunt.Intel snapshot(String version) {
    return new PriorityHunt.Intel(List.of(new PriorityHunt.Indicator("id-"+version,"203.0.113.10","stix:test.example",
        80, START, START.minusSeconds(60),START.plusSeconds(3600),"ip")),false,"");
  }
  private static PriorityHuntIntel.Refresh full(PriorityHunt.Intel snapshot,String etag) {
    return new PriorityHuntIntel.Refresh(true,false,snapshot,etag,MODIFIED,"");
  }
  private static PriorityHuntIntel.Refresh unchanged(String etag) {
    return new PriorityHuntIntel.Refresh(true,true,null,etag,MODIFIED,"");
  }
  private static PriorityHuntIntel.Refresh failure() {
    return new PriorityHuntIntel.Refresh(false,false,null,null,null,"STIX 피드를 갱신하지 못했습니다.");
  }
  private List<Long> rows() { return db.queryForList("select id from alert_instances order by id",Long.class); }
  private long onlyId() { var ids = rows(); assertThat(ids).hasSize(1); return ids.getFirst(); }
  private Map<String,Object> alert(long id) { return db.queryForMap("select * from alert_instances where id=?",id); }
  private static Timestamp ts(Instant at) { return Timestamp.from(at); }
  private static Instant seconds(Instant at) { return at.truncatedTo(ChronoUnit.SECONDS); }
  private static Instant time(Map<String,Object> row,String name) {
    return row.get(name) instanceof Timestamp value ? value.toInstant() : null;
  }
}
