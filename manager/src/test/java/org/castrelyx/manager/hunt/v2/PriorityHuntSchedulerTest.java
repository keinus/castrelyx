package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@ActiveProfiles("test")
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:priority-schedule;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "manager.hunt.priority-enabled=false"
})
class PriorityHuntSchedulerTest {
  @Autowired PriorityHuntScheduler scheduler;
  @Autowired PriorityHuntStore store;
  @Autowired PriorityHuntRanges ranges;
  @Autowired PriorityHuntSourceLedger ledger;
  @Autowired JdbcTemplate db;
  @MockitoBean PriorityHuntIntel intel;
  @MockitoBean PriorityHuntTelemetry telemetry;
  @MockitoBean PriorityHuntNovelTelemetry novel;
  @MockitoBean PriorityHuntFirewall firewall;
  private static final Instant NOW = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
  private static final PriorityHunt.Indicator IOC = new PriorityHunt.Indicator(
      "local:1", "93.184.216.34", "lab", 85, NOW.minusSeconds(100), null, NOW.plusSeconds(86400));

  private static PriorityHunt.Telemetry healthy(Instant at, Map<String,Instant> registered) {
    Instant sample = at.minusSeconds(2);
    var signals = Map.of("AUTH",sample,"AUTH_SESSION",sample,"PROCESS_NETWORK",sample,"ROUTER_FLOW",sample,"DOMAIN",sample,"SHA256",sample);
    return new PriorityHunt.Telemetry(List.of(), false, sample, sample, registered, false, signals, 1L,
        registered.keySet().stream().collect(java.util.stream.Collectors.toMap(source -> source,source -> signals)));
  }

  @BeforeEach
  void resetSchedule() {
    db.update("delete from hunt_priority_windows");
    db.update("delete from hunt_priority_source_ledger");
    db.update("delete from asset_source_bindings where source_id='coverage-probe'");
    db.update("delete from assets where asset_uid='coverage-probe'");
    db.update("update hunt_priority_worker set lease_id=null, lease_until=null where id=1");
    db.update("update hunt_priority_state set scan_status='WAITING', scan_message='', last_attempt_at=null, last_success_at=null, coverage_json=null where id=1");
    when(intel.load(any())).thenReturn(new PriorityHunt.Intel(List.of(IOC), false, ""));
    when(telemetry.readActivity(any(), any(), any())).thenAnswer(c -> healthy(c.getArgument(1), Map.of()));
    when(novel.read(any(), any(), any())).thenAnswer(c ->
        new PriorityHuntNovelTelemetry.Snapshot(List.of(), false, c.getArgument(1), false));
    when(firewall.inspect(any(), any(), any(), anyList(), anyList())).thenAnswer(c ->
        new PriorityHuntFirewall.Snapshot(List.of(),false,c.getArgument(1),0));
    when(telemetry.readIndicators(any(), any(), any(), anyList())).thenAnswer(call -> {
      Instant end = call.getArgument(1);
      return healthy(end, Map.of());
    });
  }

  @Test void scansWithoutAnAnalystAndResumesHistoricalWindows() {
    scheduler.runOnce(NOW);
    scheduler.runOnce(NOW.plusSeconds(60));
    verify(telemetry, times(4)).readIndicators(any(), any(), any(), anyList());
    assertThat(store.list(null).status()).isEqualTo("PARTIAL");
    assertThat(store.list(null).lastSuccessAt()).isEqualTo(NOW.plusSeconds(60));
    assertThat(db.queryForObject("select count(*) from hunt_priority_windows where scope_id not in (?,?,?)", Integer.class, PriorityHuntScheduler.ACCOUNT_SCOPE, PriorityHuntScheduler.NOVEL_SCOPE, PriorityHuntScheduler.FIREWALL_SCOPE)).isOne();
  }

  @Test void firstAccountCycleIncludesYesterdayAndStoresAnActualLiveInterval() {
    scheduler.runOnce(NOW);
    var floor = db.queryForObject("select replay_floor from hunt_priority_windows where scope_id=?",
        java.sql.Timestamp.class, PriorityHuntScheduler.ACCOUNT_SCOPE);
    assertThat(floor).isNotNull();
    assertThat(floor.toInstant()).isEqualTo(NOW.minus(Duration.ofDays(1)));
    assertThat(db.queryForObject("select coverage_json from hunt_priority_state where id=1", String.class))
        .contains(NOW.minus(Duration.ofMinutes(35)).toString());
    for (String id : List.of(PriorityHuntScheduler.FIREWALL_SCOPE,PriorityHuntScheduler.NOVEL_SCOPE)) {
      var checkpoint = ranges.windows().get(id);
      assertThat(checkpoint.floor()).isEqualTo(NOW.minus(Duration.ofDays(1)));
      assertThat(checkpoint.before()).isBefore(NOW);
    }
  }

  @Test void reportsWhichSourceCouldCompleteTheAccountHuntWhenAnotherHasOnlyAuthentication() {
    var seen = NOW.minusSeconds(5);
    var live = new PriorityHunt.Telemetry(List.of(),false,null,seen,Map.of("AGENT:a",seen,"AGENT:b",seen),false,
        Map.of("AUTH",seen,"AUTH_SESSION",seen,"PROCESS_NETWORK",seen),27L,
        Map.of("AGENT:a",Map.of("AUTH",seen,"AUTH_SESSION",seen,"PROCESS_NETWORK",seen),"AGENT:b",Map.of("AUTH",seen)));
    doReturn(live).when(telemetry).readActivity(any(),eq(NOW),eq(NOW));
    scheduler.runOnce(NOW);
    var lane = store.latestScan().coverage().stream().filter(c -> c.detector().equals("ACCOUNT_SEQUENCE")).findFirst().orElseThrow();
    assertThat(lane.status()).isEqualTo("PARTIAL");
    assertThat(lane.examined()).isEqualTo(27L);
    assertThat(lane.matches()).isZero();
    assertThat(lane.sources()).anyMatch(s -> s.source().equals("AGENT:a") && s.status().equals("READY"))
        .anyMatch(s -> s.source().equals("AGENT:b") && s.status().equals("PARTIAL") && s.message().contains("프로세스"));
  }

  @Test void checksForNewPeriodicRouterDestinationsWithoutAnyConfiguredIoc() {
    when(intel.load(any())).thenReturn(new PriorityHunt.Intel(List.of(), false, ""));
    scheduler.runOnce(NOW);
    assertThat(store.list(null).coverage()).anyMatch(c -> c.detector().equals("NEW_DESTINATION_PERIODIC") && c.status().equals("READY"));
    verify(novel).read(NOW.minus(Duration.ofMinutes(65)), NOW, NOW);
    verify(intel).load(NOW);
  }

  @Test void aFreshRouterWithTooLittleVisitHistoryRemainsPartialInPublishedAndRetainedCoverage() {
    when(novel.read(any(),any(),any())).thenAnswer(call -> {
      Instant seen = call.getArgument(1);
      return new PriorityHuntNovelTelemetry.Snapshot(List.of(),false,seen,true,45L,0,0,
          Map.of("new-router",seen,"ready-router",seen),java.util.Set.of("new-router"));
    });
    scheduler.runOnce(NOW);
    var lane = store.latestScan().coverage().stream().filter(c -> PriorityHuntNovelDetector.KIND.equals(c.detector())).findFirst().orElseThrow();
    assertThat(lane.sources()).anyMatch(s -> s.source().equals("SECURITY_ROUTER:new-router") && s.status().equals("PARTIAL"))
        .anyMatch(s -> s.source().equals("SECURITY_ROUTER:ready-router") && s.status().equals("READY"));
    assertThat(db.queryForList("select distinct coverage_state from hunt_priority_source_intervals where scope_id=? and source_key=?",
        String.class,PriorityHuntScheduler.NOVEL_SCOPE,HuntWorkspace.hash("SECURITY_ROUTER:new-router"))).containsExactly("PARTIAL");
  }

  @Test void retriesOnlyTheDeferredSourceAfterTheLiveReadsAndIncludesItsCorrelationContext() {
    var start = NOW.minus(Duration.ofHours(4));
    var end = start.plus(Duration.ofMinutes(4));
    String sensor = "AGENT:busy-source";
    ledger.record(PriorityHuntScheduler.ACCOUNT_SCOPE,NOW.minusSeconds(60),List.of(new PriorityHunt.Coverage(
        "ACCOUNT_SEQUENCE","PARTIAL","조회 한도",end,start,end,12L,null,
        List.of(new PriorityHunt.SourceCoverage(sensor,"test-host","PARTIAL",end,"조회 한도")))));
    doReturn(healthy(end,Map.of(sensor,end))).when(telemetry).readActivity(any(),any(),any(),eq(sensor));
    scheduler.runOnce(NOW);
    var ordered = inOrder(telemetry);
    ordered.verify(telemetry).readActivity(NOW.minus(Duration.ofMinutes(35)),NOW,NOW);
    ordered.verify(telemetry).readActivity(start.minus(Duration.ofMinutes(30)),end.plus(Duration.ofMinutes(30)),NOW,sensor);
    assertThat(ledger.retry(PriorityHuntScheduler.ACCOUNT_SCOPE,NOW.plusSeconds(61))).isNull();
  }

  @Test void configuredStopKeepsTheLastCompletedScanTimeVisible() {
    scheduler.runOnce(NOW);
    scheduler.reportDisabled();
    var stopped = store.latestScan();
    assertThat(stopped.status()).isEqualTo("DISABLED");
    assertThat(stopped.lastSuccessAt()).isEqualTo(NOW);
    assertThat(stopped.coverage()).allMatch(lane -> "DISABLED".equals(lane.status()));
  }

  @Test void reportsLimitedNovelCoverageAndRetriesAnInterruptedCatchupWithoutBlockingLiveHunting() {
    scheduler.runOnce(NOW);
    var resumed = NOW.plus(Duration.ofHours(3));
    var afterGap = NOW.plus(Duration.ofMinutes(30));
    doThrow(new IllegalStateException("private SQL")).when(novel).read(any(), eq(afterGap), eq(resumed));
    scheduler.runOnce(resumed);
    verify(novel).read(resumed.minus(Duration.ofMinutes(65)), resumed, resumed);
    assertThat(store.list(null).coverage()).anyMatch(c -> c.detector().equals("NEW_DESTINATION_PERIODIC")
        && c.status().equals("PARTIAL") && c.message().contains("재시도"));
    var retried = resumed.plusSeconds(60);
    doReturn(new PriorityHuntNovelTelemetry.Snapshot(List.of(),true,retried,false))
        .when(novel).read(any(),eq(retried),eq(retried));
    scheduler.runOnce(retried);
    verify(novel).read(NOW.minus(Duration.ofMinutes(60)), afterGap, retried);
    assertThat(store.list(null).coverage()).anyMatch(c -> c.detector().equals("NEW_DESTINATION_PERIODIC")
        && c.status().equals("PARTIAL") && c.message().contains("조회 한도"));
  }

  @Test void failingReadsPreserveTheCheckpointAndReportFailure() {
    scheduler.runOnce(NOW);
    var before = db.queryForMap("select live_until, replay_before from hunt_priority_windows where scope_id not in (?,?,?)", PriorityHuntScheduler.ACCOUNT_SCOPE, PriorityHuntScheduler.NOVEL_SCOPE, PriorityHuntScheduler.FIREWALL_SCOPE);
    doThrow(new IllegalStateException("private details")).when(telemetry).readIndicators(any(),any(),any(),anyList());
    scheduler.runOnce(NOW.plusSeconds(120));
    var failed = store.list(null);
    assertThat(failed.status()).isEqualTo("PARTIAL");
    assertThat(failed.coverage()).anyMatch(c -> c.detector().equals("IOC_OBSERVATION") && c.status().equals("FAILED"));
    assertThat(failed.lastSuccessAt()).isEqualTo(NOW.plusSeconds(120));
    assertThat(failed.message()).doesNotContain("private details");
    assertThat(db.queryForMap("select live_until, replay_before from hunt_priority_windows where scope_id not in (?,?,?)", PriorityHuntScheduler.ACCOUNT_SCOPE, PriorityHuntScheduler.NOVEL_SCOPE, PriorityHuntScheduler.FIREWALL_SCOPE)).isEqualTo(before);
  }

  @Test void scansAccountActivityEvenWithoutIndicatorsOrAlarms() {
    when(intel.load(any())).thenReturn(new PriorityHunt.Intel(List.of(), false, ""));
    scheduler.runOnce(NOW);
    var queue = store.list(null);
    assertThat(queue.status()).isEqualTo("PARTIAL");
    assertThat(queue.coverage()).anyMatch(c -> c.detector().equals("ACCOUNT_SEQUENCE") && c.status().equals("READY"));
    assertThat(queue.coverage()).anyMatch(c -> c.detector().equals("IOC_OBSERVATION") && c.status().equals("NEEDS_CONFIGURATION"));
    verify(telemetry).readActivity(any(), eq(NOW), eq(NOW));
    verify(telemetry, never()).readIndicators(any(), any(), any(), anyList());
  }

  @Test void longOutageRestartsEvenAnUnfinishedReplayFromTheEndOfTheGap() {
    scheduler.runOnce(NOW);
    Instant resumed = NOW.plus(Duration.ofDays(1));
    scheduler.runOnce(resumed);

    Instant liveStart = resumed.minus(Duration.ofHours(2));
    verify(telemetry).readIndicators(eq(liveStart), eq(resumed), eq(resumed), anyList());
    verify(telemetry).readIndicators(any(), eq(liveStart.plus(Duration.ofMinutes(30))), eq(resumed), anyList());
  }

  @Test void sensorHeartbeatAloneCannotProveTheAccountDetectionRangeWasCovered() {
    doReturn(new PriorityHunt.Telemetry(List.of(), false, null, NOW)).when(telemetry).readActivity(any(), any(), any());
    scheduler.runOnce(NOW);
    assertThat(store.list(null).coverage()).anyMatch(c -> c.detector().equals("ACCOUNT_SEQUENCE")
        && c.status().equals("PARTIAL") && c.message().contains("인증"));
  }

  @Test void delayedDataAndStorageFailureAreDistinctFromCompletedZero() {
    var recent = new PriorityHunt.Indicator("local:active", IOC.value(), "lab", 85, NOW, NOW.minusSeconds(60), null);
    when(intel.load(any())).thenReturn(new PriorityHunt.Intel(List.of(recent), false, ""));
    scheduler.runOnce(NOW);
    assertThat(store.list(null).status()).isEqualTo("READY");
    assertThat(store.list(null).cases()).isEmpty();
    Instant later = NOW.plusSeconds(120);
    var stale = healthy(later.minusSeconds(1200), Map.of());
    doReturn(stale).when(telemetry).readActivity(any(), eq(later), eq(later));
    scheduler.runOnce(later);
    assertThat(store.list(null).status()).isEqualTo("DELAYED");
    doThrow(new IllegalStateException("sensitive SQL")).when(telemetry).readActivity(any(), any(), any());
    doThrow(new IllegalStateException("sensitive SQL")).when(telemetry).readIndicators(any(), any(), any(), anyList());
    doThrow(new IllegalStateException("sensitive SQL")).when(novel).read(any(), any(), any());
    doThrow(new IllegalStateException("sensitive SQL")).when(firewall).inspect(any(),any(),any(),anyList(),anyList());
    scheduler.runOnce(later.plusSeconds(30));
    assertThat(store.list(null).status()).isEqualTo("FAILED");
    assertThat(store.list(null).message()).doesNotContain("sensitive SQL");
  }

  @ParameterizedTest @ValueSource(booleans = {true, false})
  void separatesRegisteredSensorLagFromMissingInputsEvenIfOtherSensorsAreFresh(boolean hasOlderRows) {
    db.update("insert into assets(asset_uid,name,asset_type) values('coverage-probe','coverage','WINDOWS_HOST')");
    db.update("insert into asset_source_bindings(asset_id,source_type,source_id,attributed_since)"
        + " select id,'AGENT','coverage-probe',? from assets where asset_uid='coverage-probe'",
        java.sql.Timestamp.from(NOW.minusSeconds(3600)));
    when(intel.load(any())).thenReturn(new PriorityHunt.Intel(List.of(),false,""));
    Map<String,Instant> sources = hasOlderRows ? Map.of("AGENT:coverage-probe",NOW.minusSeconds(1200)) : Map.of();
    doReturn(healthy(NOW,sources)).when(telemetry).readActivity(any(),eq(NOW),eq(NOW));
    scheduler.runOnce(NOW);
    assertThat(store.list(null).coverage()).anyMatch(c -> c.detector().equals("ACCOUNT_SEQUENCE")
        && c.status().equals(hasOlderRows ? "DELAYED" : "PARTIAL"));
  }

  @Test void changingTheIndicatorTypeOrVersionSchedulesANewHistoricalWindow() {
    var domain = new PriorityHunt.Indicator("same", "example.test", "feed", 80, NOW, NOW.minusSeconds(7200), null, "domain");
    var hash = new PriorityHunt.Indicator("same", "a".repeat(64), "feed", 80, NOW, NOW.minusSeconds(7200), null, "sha256");
    when(intel.load(any())).thenReturn(new PriorityHunt.Intel(List.of(domain),false,""),
        new PriorityHunt.Intel(List.of(hash),false,""));
    scheduler.runOnce(NOW);
    scheduler.runOnce(NOW.plusSeconds(60));
    verify(telemetry, times(2)).readIndicators(any(), any(), eq(NOW), eq(List.of(domain)));
    verify(telemetry, times(2)).readIndicators(any(), any(), eq(NOW.plusSeconds(60)), eq(List.of(hash)));
    assertThat(db.queryForObject("select count(*) from hunt_priority_windows where scope_id not in (?,?,?)", Integer.class,
        PriorityHuntScheduler.ACCOUNT_SCOPE, PriorityHuntScheduler.NOVEL_SCOPE, PriorityHuntScheduler.FIREWALL_SCOPE)).isEqualTo(2);
  }

  @Test void lateAccountRecordsTriggerReplayWithoutAnIocOrAnAnalyst() {
    when(intel.load(any())).thenReturn(new PriorityHunt.Intel(List.of(),false,""));
    scheduler.runOnce(NOW);
    Instant next = NOW.plusSeconds(60);
    Instant older = NOW.minus(Duration.ofHours(5));
    doReturn(new PriorityHuntTelemetry.LateWindow(older,older.plusSeconds(60)))
        .when(telemetry).lateActivity(eq(NOW.minusMillis(1)),eq(next),any());
    scheduler.runOnce(next);
    verify(telemetry).readActivity(eq(older.minus(Duration.ofMinutes(30))),
        eq(older.plusSeconds(60).plus(Duration.ofMinutes(30)).plusMillis(1)),eq(next));
    assertThat(store.list(null).coverage()).anyMatch(c -> c.detector().equals("ACCOUNT_SEQUENCE")
        && c.status().equals("READY"));
  }

  @Test void graduallyRechecksUnstampedCanonicalHistoryAfterLiveHuntingAndPersistsEachSlot() {
    when(intel.load(any())).thenReturn(new PriorityHunt.Intel(List.of(),false,""));
    Instant tick = Instant.parse("2026-11-30T16:00:00Z");
    Instant previous = tick.minusSeconds(600);
    ranges.save(new PriorityHuntRanges.Window(PriorityHuntScheduler.ACCOUNT_SCOPE, previous, tick.minusSeconds(60),
        null,null,previous,PriorityHuntRanges.NORMAL_STEP,false,true,null,previous));
    var from = ArgumentCaptor.forClass(Instant.class);
    var until = ArgumentCaptor.forClass(Instant.class);
    scheduler.runOnce(tick);
    var order = inOrder(telemetry);
    order.verify(telemetry).readActivity(eq(tick.minusSeconds(2100)),eq(tick),eq(tick));
    order.verify(telemetry).unstampedActivity(from.capture(),until.capture(),eq(tick));
    assertThat(from.getValue()).isAfterOrEqualTo(tick.minus(Duration.ofDays(30)));
    assertThat(until.getValue()).isBeforeOrEqualTo(tick.minusSeconds(2100));
    assertThat(Duration.between(from.getValue(),until.getValue())).isLessThanOrEqualTo(Duration.ofHours(6));
    assertThat(ranges.windows().get(PriorityHuntScheduler.ACCOUNT_SCOPE).fullScheduledAt()).isEqualTo(tick);
    scheduler.runOnce(tick.plusSeconds(60));
    verify(telemetry, times(1)).unstampedActivity(any(),any(),any());
    Instant next = tick.plusSeconds(600);
    doAnswer(call -> {
      Instant point = ((Instant)call.getArgument(0)).plusSeconds(4);
      return new PriorityHuntTelemetry.LateWindow(point,point);
    }).when(telemetry).unstampedActivity(any(),any(),eq(next));
    scheduler.runOnce(next);
    verify(telemetry).unstampedActivity(from.capture(),until.capture(),eq(next));
    assertThat(from.getValue()).isEqualTo(until.getAllValues().getFirst());
    Instant point = from.getValue().plusSeconds(4);
    verify(telemetry).readActivity(eq(point.minusSeconds(1800)),eq(point.plusSeconds(1800).plusMillis(1)),eq(next));
    Instant due = next.plusSeconds(600);
    doThrow(new IllegalStateException("unavailable")).when(telemetry).unstampedActivity(any(),any(),eq(due));
    scheduler.runOnce(due);
    assertThat(ranges.windows().get(PriorityHuntScheduler.ACCOUNT_SCOPE).fullScheduledAt()).isEqualTo(next);
    scheduler.runOnce(due.plusSeconds(60));
    verify(telemetry).unstampedActivity(any(),any(),eq(due.plusSeconds(60)));
    assertThat(ranges.windows().get(PriorityHuntScheduler.ACCOUNT_SCOPE).fullScheduledAt()).isEqualTo(due);
  }

  @Test void aClippedLiveWindowDuringOlderReplayIsEventuallyReadInFull() {
    String scope = PriorityHuntScheduler.ACCOUNT_SCOPE;
    scheduler.runOnce(NOW);
    Instant oldEnd = NOW.minus(Duration.ofDays(2));
    db.update("update hunt_priority_windows set replay_before=?,replay_floor=? where scope_id=?",
        java.sql.Timestamp.from(oldEnd),java.sql.Timestamp.from(oldEnd.minus(Duration.ofHours(8))),scope);
    Instant clipped = NOW.plusSeconds(60);
    doReturn(new PriorityHunt.Telemetry(List.of(),true,null,clipped)).when(telemetry).readActivity(any(),eq(clipped),eq(clipped));
    scheduler.runOnce(clipped);
    assertThat(db.queryForObject("select pending_until from hunt_priority_windows where scope_id=?", java.sql.Timestamp.class, scope)
        .toInstant()).isEqualTo(clipped);
    scheduler.runOnce(clipped.plusSeconds(60));
    scheduler.runOnce(clipped.plusSeconds(120));
    verify(telemetry).readActivity(eq(clipped.minus(Duration.ofMinutes(35))),eq(clipped),eq(clipped.plusSeconds(120)));
    assertThat(db.queryForObject("select pending_until from hunt_priority_windows where scope_id=?", java.sql.Timestamp.class, scope)).isNull();
  }

  @Test void newIndicatorReplaysOlderHistoryEvenIfItsFirstLiveQueryClips() {
    var domain = new PriorityHunt.Indicator("first-domain", "example.test", "lab", 80, NOW, NOW.minus(Duration.ofHours(9)), null, "domain");
    var indicators = List.of(domain);
    when(intel.load(any())).thenReturn(new PriorityHunt.Intel(indicators,false,""));
    doReturn(new PriorityHunt.Telemetry(List.of(),true,NOW,NOW)).when(telemetry)
        .readIndicators(any(),eq(NOW),eq(NOW),eq(indicators));
    scheduler.runOnce(NOW);
    Instant next = NOW.plusSeconds(60);
    scheduler.runOnce(next);
    verify(telemetry).readIndicators(eq(domain.validFrom()),any(),eq(next),eq(indicators));
    scheduler.runOnce(next.plusSeconds(60));
    verify(telemetry).readIndicators(eq(NOW.minus(Duration.ofMinutes(35))),eq(NOW),eq(next.plusSeconds(60)),eq(indicators));
    assertThat(store.list(null).coverage()).anyMatch(c -> c.detector().equals("IOC_OBSERVATION") && c.status().equals("READY"));
    assertThat(db.queryForObject("select full_scheduled_at from hunt_priority_windows where scope_id not in (?,?,?)", java.sql.Timestamp.class,
        PriorityHuntScheduler.ACCOUNT_SCOPE, PriorityHuntScheduler.NOVEL_SCOPE, PriorityHuntScheduler.FIREWALL_SCOPE).toInstant()).isEqualTo(NOW);
  }

  @Test void shortCatchupIncludesTheFullScenarioWindowBeforePreviousSuccess() {
    scheduler.runOnce(NOW);
    Instant resumed = NOW.plus(Duration.ofMinutes(119));
    scheduler.runOnce(resumed);
    verify(telemetry).readIndicators(eq(NOW.minus(Duration.ofMinutes(30))), eq(resumed), eq(resumed), anyList());
  }

  @Test void dataOnlyInTheCorrelationOverlapDoesNotCoverTheHistoricalInterval() {
    Instant end = NOW.minus(Duration.ofMinutes(5));
    Instant padding = end.minus(Duration.ofHours(6)).minusSeconds(1);
    doReturn(new PriorityHunt.Telemetry(List.of(), false, padding, padding)).when(telemetry)
        .readIndicators(any(), eq(end), eq(NOW), anyList());
    scheduler.runOnce(NOW);
    assertThat(db.queryForObject("select replay_incomplete from hunt_priority_windows where scope_id not in (?,?,?)", Boolean.class, PriorityHuntScheduler.ACCOUNT_SCOPE, PriorityHuntScheduler.NOVEL_SCOPE, PriorityHuntScheduler.FIREWALL_SCOPE)).isTrue();
  }

  @Test void missingHistoricalCoverageRemainsVisibleWhenTheLiveWindowIsHealthy() {
    var recentIndicator = new PriorityHunt.Indicator("local:2", IOC.value(), "lab", 85,
        NOW, NOW.minus(Duration.ofHours(3)), null);
    when(intel.load(any())).thenReturn(new PriorityHunt.Intel(List.of(recentIndicator), false, ""));
    doReturn(new PriorityHunt.Telemetry(List.of(), false, null, null)).when(telemetry)
        .readIndicators(any(), eq(NOW.minus(Duration.ofMinutes(5))), any(), anyList());

    scheduler.runOnce(NOW);
    scheduler.runOnce(NOW.plusSeconds(60));

    assertThat(store.list(null).status()).isEqualTo("PARTIAL");
    assertThat(store.list(null).message()).contains("과거 구간").doesNotContain("소급 분석하고");
    assertThat(db.queryForObject("select replay_incomplete from hunt_priority_windows where scope_id not in (?,?,?)", Boolean.class, PriorityHuntScheduler.ACCOUNT_SCOPE, PriorityHuntScheduler.NOVEL_SCOPE, PriorityHuntScheduler.FIREWALL_SCOPE)).isTrue();
  }

  @Test void sensorCoverageCapDoesNotReportTheEventWindowAsUnusable() {
    doReturn(new PriorityHunt.Telemetry(List.of(), false, NOW.minusSeconds(5), NOW.minusSeconds(4), Map.of(), true))
        .when(telemetry).readIndicators(any(), eq(NOW), eq(NOW), anyList());
    scheduler.runOnce(NOW);
    assertThat(store.list(null).message()).contains("수집원 목록").doesNotContain("사건 판정을 보류");
  }

  @ParameterizedTest @ValueSource(booleans = {true, false})
  void historicalCoverageChecksEachSourceRegisteredInTheWindow(boolean alreadyBound) {
    db.update("insert into assets(asset_uid, name, asset_type) values('coverage-probe','coverage','WINDOWS_HOST')");
    db.update("insert into asset_source_bindings(asset_id,source_type,source_id,attributed_since)"
        + " select id,'AGENT','coverage-probe',? from assets where asset_uid='coverage-probe'",
        java.sql.Timestamp.from(NOW.minusSeconds(alreadyBound ? 7200 : 60)));
    var recent = new PriorityHunt.Indicator("local:3", IOC.value(), "lab", 85, NOW, NOW.minusSeconds(10800), null);
    when(intel.load(any())).thenReturn(new PriorityHunt.Intel(List.of(recent), false, ""));
    doReturn(healthy(NOW, Map.of("AGENT:coverage-probe", NOW)))
        .when(telemetry).readIndicators(any(), eq(NOW), eq(NOW), anyList());

    doReturn(healthy(NOW, Map.of("AGENT:coverage-probe", NOW))).when(telemetry).readActivity(any(), eq(NOW), eq(NOW));
    scheduler.runOnce(NOW);

    assertThat(store.list(null).status()).isEqualTo(alreadyBound ? "PARTIAL" : "READY");
    assertThat(db.queryForObject("select replay_incomplete from hunt_priority_windows where scope_id not in (?,?,?)", Boolean.class, PriorityHuntScheduler.ACCOUNT_SCOPE, PriorityHuntScheduler.NOVEL_SCOPE, PriorityHuntScheduler.FIREWALL_SCOPE)).isEqualTo(alreadyBound);
  }

  @Test void largeIndicatorSetsRotateSoEachDestinationIsAnalyzed() {
    var indicators = IntStream.rangeClosed(1, 101).mapToObj(n -> new PriorityHunt.Indicator(
        "local:" + n, "203.0.113." + n, "lab", 80, NOW, NOW.minusSeconds(1200), null)).toList();
    when(intel.load(any())).thenReturn(new PriorityHunt.Intel(indicators, false, ""));
    scheduler.runOnce(NOW);
    scheduler.runOnce(NOW.plusSeconds(60));

    ArgumentCaptor<List<PriorityHunt.Indicator>> first = ArgumentCaptor.captor(), second = ArgumentCaptor.captor();
    verify(telemetry).readIndicators(any(), eq(NOW), eq(NOW), first.capture());
    verify(telemetry).readIndicators(any(), eq(NOW.plusSeconds(60)), eq(NOW.plusSeconds(60)), second.capture());
    assertThat(first.getValue()).hasSize(100).doesNotContainAnyElementsOf(second.getValue());
    assertThat(second.getValue()).hasSize(1);
    assertThat(db.queryForObject("select count(*) from hunt_priority_windows where scope_id not in (?,?,?)", Integer.class, PriorityHuntScheduler.ACCOUNT_SCOPE, PriorityHuntScheduler.NOVEL_SCOPE, PriorityHuntScheduler.FIREWALL_SCOPE)).isEqualTo(2);
  }

  @Test void conflictedAgentStillCountsForCoverageAndCannotIdentifyAnEndpoint() {
    db.update("insert into assets(asset_uid,name,asset_type) values('coverage-probe','coverage','WINDOWS_HOST')");
    db.update("insert into asset_source_bindings(asset_id,source_type,source_id)"
        + " select id,'AGENT','coverage-probe' from assets where asset_uid='coverage-probe'");
    db.update("insert into agent_binding_observations(source_id,observed_at,asset_uid,conflicted) values(?,?,null,true)",
        "coverage-probe", java.sql.Timestamp.from(NOW));
    try {
      var sources = ranges.sources();
      assertThat(sources.registered()).containsKey("AGENT:coverage-probe");
      assertThat(sources.agents()).noneMatch(binding -> binding.sourceId().equals("coverage-probe"));
    } finally {
      db.update("delete from agent_binding_observations where source_id='coverage-probe'");
    }
  }
}
