package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.castrelyx.manager.hunt.v2.PriorityHunt.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:hunt-followups;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "manager.hunt.priority-enabled=false"})
@ActiveProfiles("test")
@Transactional
class HuntFollowUpsTest {
  @Autowired PriorityHuntStore store;
  @Autowired HuntFollowUps follow;
  private final Instant start = Instant.now().truncatedTo(ChronoUnit.MILLIS).minusSeconds(6000);

  private Match observation(String group, int offset) {
    var at = start.plusSeconds(offset);
    return new Match(group, "신규 목적지 통신", null, null, "10.0.0.2", "1.1.1.1", "router",
        "P3", "LOW", at, at, 1, List.of("새 목적지 관측"), List.of(), List.of(
            new Evidence("wire-" + offset, "router", "zeek.conn", at, "관측"),
            new Evidence("baseline-" + offset, "router", "history.baseline", at, "기준 조회", "CONTEXT", "history-" + offset)),
        List.of("wire-" + offset), "NEW_DESTINATION_PERIODIC", "ip", "1.1.1.1", "UNKNOWN", List.of());
  }

  @Test void rotatesRetainedNovelObservationsAndClosesOnlyOnLinkedEarlierCounterevidence() {
    var first = observation("one", 10);
    var second = observation("two", 20);
    store.publish(start.plusSeconds(22), new Scan("READY", "완료", List.of(first, second)));
    var selected = follow.priorVisitCandidates(start, 1);
    assertThat(selected).hasSize(1);
    follow.markPriorVisitsChecked(selected, start.plusSeconds(30));
    var next = follow.priorVisitCandidates(start, 1).getFirst();
    assertThat(next.groupKey()).isNotEqualTo(selected.getFirst().groupKey());
    var wrong = new Evidence("old-other", "another-router", "activity.explained", start.minusSeconds(500),
        "기존 방문", "COUNTEREVIDENCE", "another-router:old-other");
    var changed = new ArrayList<>(next.evidence());
    changed.add(wrong);
    store.publish(start.plusSeconds(32), new Scan("READY", "완료", List.of(next.withEvidence(changed, List.of()))));
    assertThat(follow.priorVisitCandidates(start, 10)).hasSize(2);
    var prior = new Evidence("older-wire", "router", "activity.explained", start.minusSeconds(600),
        "기존 방문", "COUNTEREVIDENCE", "router:older-wire");
    changed.add(prior);
    store.publish(start.plusSeconds(34), new Scan("READY", "완료", List.of(next.withEvidence(changed, List.of()))));
    assertThat(follow.priorVisitCandidates(start, 10)).extracting(Match::groupKey).containsExactly(selected.getFirst().groupKey());
    var id = store.list(null).cases().stream().filter(i -> next.groupKey().equals(i.match().groupKey())).findFirst().orElseThrow().id();
    var history = follow.history(List.of(id)).get(id);
    assertThat(history.getFirst().status()).isEqualTo("EXPLAINED");
    assertThat(history.getFirst().evidence()).extracting(HuntFollowUps.EvidenceRef::originId).contains("router:older-wire");
    assertThat(history).extracting(HuntFollowUps.Decision::status).contains("TRACKING");
    assertThat(follow.priorVisitCandidates(start.plusSeconds(3600), 10)).isEmpty();
  }


  @Test void closedGapsOnlyReopenOnNewMatchingCoverageAndJoinDisjointHistoricalIntervals() {
    var observation = observation("backfill", 0);
    var end = start.plusSeconds(1800);
    store.publish(start.plusSeconds(1), new Scan("READY", "완료", List.of(observation)));
    var id = store.list(null).cases().getFirst().id();
    store.publish(end, new Scan("FAILED", "수집 실패", List.of()));
    var deficient = follow.history(List.of(id)).get(id);
    assertThat(deficient.getFirst().status()).isEqualTo("INSUFFICIENT_DATA");
    store.publish(end.plusSeconds(60), new Scan("FAILED", "수집 실패", List.of()));
    assertThat(follow.history(List.of(id)).get(id)).isEqualTo(deficient);
    var secondHalf = covered(start.plusSeconds(900), end);
    var unrelatedLive = covered(end.plusSeconds(1), end.plusSeconds(120));
    store.publish(end.plusSeconds(180), new Scan("PARTIAL", "소급 조사", List.of(), List.of(unrelatedLive, secondHalf)));
    var partial = follow.history(List.of(id)).get(id);
    assertThat(partial.getFirst().status()).isEqualTo("INSUFFICIENT_DATA");
    assertThat(partial.getFirst().coverageFrom()).isEqualTo(start.plusSeconds(900));
    store.publish(end.plusSeconds(240), new Scan("PARTIAL", "소급 조사", List.of(), List.of(secondHalf)));
    assertThat(follow.history(List.of(id)).get(id)).isEqualTo(partial);
    var firstHalf = covered(start, start.plusSeconds(900));
    store.publish(end.plusSeconds(300), new Scan("PARTIAL", "소급 조사", List.of(), List.of(unrelatedLive, firstHalf)));
    var confirmed = follow.history(List.of(id)).get(id);
    assertThat(confirmed.getFirst().status()).isEqualTo("NO_ADDITIONAL_EVIDENCE");
    assertThat(confirmed.getFirst().coverageFrom()).isEqualTo(start);
    assertThat(confirmed.getFirst().coverageUntil()).isEqualTo(end);
  }


  @Test void firewallDeadlineStartsAtPortThresholdAndNeedsBoundInboundAndAuthenticationTelemetry() {
    var threshold = start.plusSeconds(45);
    var end = threshold.plusSeconds(1800);
    var proof = new Evidence("tenth", "gateway", "firewall.threshold", threshold, "10개 포트 차단", "DERIVED", "gateway:tenth");
    var item = new Match("firewall", "차단 이후 접근", "target", "서버", "192.0.2.7", "10.0.0.9", "gateway",
        "P2", "MEDIUM", start, threshold.plusSeconds(9), 10, List.of(), List.of(), List.of(proof),
        List.of(), "FIREWALL_ACCESS", "ip", "10.0.0.9", "CONFIRMED", List.of());
    store.publish(threshold.plusSeconds(10), new Scan("READY", "완료", List.of(item)));
    var id = store.list(null).cases().getFirst().id();
    var syslog = new SourceCoverage("SYSLOG:gateway", null, "READY", end, "차단");
    var agent = new SourceCoverage("AGENT:receiving", "target", "READY", end, "호스트");
    var auth = new SourceCoverage("AGENT_AUTH:receiving", "target", "READY", end, "인증");
    var wrongSocket = new SourceCoverage("AGENT_INBOUND:other", "target", "READY", end, "수신");
    var scope = new Coverage("FIREWALL_ACCESS", "READY", "조회", end, threshold, end, 4L, 0L,
        List.of(syslog, agent, auth, wrongSocket));
    store.publish(end, new Scan("READY", "완료", List.of(), List.of(scope)));
    var decision = follow.history(List.of(id)).get(id).getFirst();
    assertThat(decision.status()).isEqualTo("INSUFFICIENT_DATA");
    assertThat(decision.windowEnd()).isEqualTo(end);
    var socket = new SourceCoverage("AGENT_INBOUND:receiving", "target", "READY", end, "수신");
    var complete = new Coverage("FIREWALL_ACCESS", "READY", "조회", end, threshold, end, 4L, 0L,
        List.of(syslog, agent, auth, socket));
    store.publish(end.plusSeconds(60), new Scan("READY", "완료", List.of(), List.of(complete)));
    assertThat(follow.history(List.of(id)).get(id).getFirst().status()).isEqualTo("NO_ADDITIONAL_EVIDENCE");
  }


  @Test void anotherIndicatorInTheSameSourceAndTimeBatchCannotCloseTheTrackedIndicator() {
    var at = start.plusSeconds(30);
    var wire = new Evidence("wire-ioc", "router", "zeek.conn", at, "지표 통신");
    var item = new Match("indicator", "지표 관측", null, null, "10.0.0.3", "1.1.1.1", "router", "P2",
        "MEDIUM", at, at, 1, List.of(), List.of(), List.of(wire));
    store.publish(at, new Scan("READY", "완료", List.of(item)));
    var id = store.list(null).cases().getFirst().id();
    var end = at.plusSeconds(1800);
    var lane = new Coverage("IOC_OBSERVATION", "READY", "지표 대조", end, at, end, 3L, 0L,
        List.of(new SourceCoverage("SECURITY_ROUTER:router", null, "READY", end, "확인")));
    store.publish(end, new Scan("READY", "완료", List.of(),
        List.of(lane.withIndicators(List.of(HuntWorkspace.hash("ip\0" + "8.8.8.8"))))));
    assertThat(follow.history(List.of(id)).get(id).getFirst().coverageStatus()).isEqualTo("INDICATOR_NOT_CHECKED");
    store.publish(end.plusSeconds(60), new Scan("READY", "완료", List.of(),
        List.of(lane.withIndicators(List.of(HuntWorkspace.hash("ip\0" + "1.1.1.1"))))));
    assertThat(follow.history(List.of(id)).get(id).getFirst().status()).isEqualTo("NO_ADDITIONAL_EVIDENCE");
  }


  @Test void newPreDeadlineSourceCoverageRecordsItsCheckTimeWithoutDuplicatingAnIdenticalReplay() {
    var observation = observation("ongoing", 0);
    store.publish(start.plusSeconds(1), new Scan("READY", "완료", List.of(observation)));
    var id = store.list(null).cases().getFirst().id();
    var until = start.plusSeconds(600);
    var lane = covered(start, until);
    store.publish(until, new Scan("PARTIAL", "확인", List.of(), List.of(lane)));
    var history = follow.history(List.of(id)).get(id);
    assertThat(history).hasSize(2);
    assertThat(history.getFirst().status()).isEqualTo("TRACKING");
    assertThat(history.getFirst().checkedAt()).isEqualTo(until);
    assertThat(history.getFirst().coverageUntil()).isEqualTo(until);
    store.publish(until.plusSeconds(60), new Scan("PARTIAL", "확인", List.of(observation), List.of(lane)));
    assertThat(follow.history(List.of(id)).get(id)).isEqualTo(history);
  }

  private Coverage covered(Instant from, Instant until) {
    return new Coverage("NEW_DESTINATION_PERIODIC", "PARTIAL", "다른 센서의 조회 한도", until, from, until, 30L, null,
        List.of(new SourceCoverage("SECURITY_ROUTER:router", null, "READY", until, "확인"),
            new SourceCoverage("SECURITY_ROUTER:other", null, "PARTIAL", until, "조회 한도")));
  }

  @Test void lateEpisodeBridgePreservesEachOriginalDecisionVersionOnOneCanonicalCase() {
    store.publish(start.plusSeconds(3610), new Scan("READY", "완료", List.of(observation("group", 0), observation("group", 3600))));
    var original = store.list(null).cases();
    assertThat(original).hasSize(2);
    var versions = follow.history(original.stream().map(Item::id).toList()).values().stream().flatMap(List::stream)
        .map(HuntFollowUps.Decision::version).toList();
    store.publish(start.plusSeconds(3620), new Scan("READY", "완료", List.of(observation("group", 1800))));
    var merged = store.list(null).cases();
    assertThat(merged).hasSize(1);
    String id = merged.getFirst().id();
    var history = follow.history(List.of(id)).get(id);
    assertThat(history).extracting(HuntFollowUps.Decision::version).containsAll(versions).doesNotHaveDuplicates();
    store.publish(start.plusSeconds(3621), new Scan("READY", "완료", List.of(observation("group", 1800))));
    assertThat(follow.history(List.of(id)).get(id)).isEqualTo(history);
    store.publish(start.plus(31, ChronoUnit.DAYS), new Scan("READY", "완료", List.of()));
    assertThat(follow.history(List.of(id))).isEmpty();
  }
}
