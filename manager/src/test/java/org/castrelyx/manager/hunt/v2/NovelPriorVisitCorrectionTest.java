package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.castrelyx.manager.auth.AuthUser;
import org.castrelyx.manager.auth.Role;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Evidence;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Match;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Scan;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("test")
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:novel-prior-visit;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
class NovelPriorVisitCorrectionTest {
  private static final AuthUser VIEWER = new AuthUser(7, "viewer", "Viewer", Role.VIEWER);
  private static final String SENSOR = "router-a";
  private static final String DESTINATION = "93.184.216.34";
  @Autowired PriorityHuntStore store;
  @Autowired HuntOverview overview;
  @Autowired HuntFollowUps followUps;

  @Test void latePriorVisitRemovesOnlyTheAffectedEpisodeFromCandidatesAndPreservesItsWarning() {
    Instant readAt = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(15);
    Instant first = readAt.minusSeconds(600);
    Match warned = observation(first, false);
    Match earlier = observation(first.minus(3, ChronoUnit.HOURS), false);
    store.publish(readAt, new Scan("PARTIAL", "Router 기록", List.of(earlier, warned)));
    var before = overview.read(VIEWER);
    assertThat(before.cases()).hasSize(2);
    String id = before.cases().stream().filter(item -> item.match().firstSeenAt().equals(first))
        .findFirst().orElseThrow().id();
    assertThat(followUps.priorVisitCandidates(first.minus(1, ChronoUnit.DAYS), 24))
        .extracting(Match::firstSeenAt).contains(first);

    Match correction = observation(first, true);
    store.publish(readAt.plusSeconds(1), new Scan("PARTIAL", "이전 방문 확인", List.of(correction)));
    store.publish(readAt.plusSeconds(2), new Scan("PARTIAL", "같은 이전 방문 재생", List.of(correction)));
    store.publish(readAt.plusSeconds(3), new Scan("PARTIAL", "기존 경고 재생", List.of(warned)));

    var after = overview.read(VIEWER);
    assertThat(after.cases()).singleElement().satisfies(item ->
        assertThat(item.match().firstSeenAt()).isEqualTo(earlier.firstSeenAt()));
    assertThat(after.activities()).singleElement().satisfies(item -> {
      assertThat(item.id()).isEqualTo(id);
      assertThat(item.match().priority()).isEqualTo("P3");
      assertThat(item.followUp().status()).isEqualTo("EXPLAINED");
      assertThat(item.followUpHistory()).extracting(HuntFollowUps.Decision::priority).contains("P2");
      assertThat(item.match().evidence()).extracting(Evidence::id).contains("late-visit", "notice-" + first);
    });
    assertThat(followUps.priorVisitCandidates(first.minus(1, ChronoUnit.DAYS), 24))
        .extracting(Match::firstSeenAt).doesNotContain(first);
  }

  private static Match observation(Instant first, boolean explained) {
    Instant last = first.plusSeconds(570), baselineEnd = first.minusSeconds(1800);
    var wire = new Evidence("wire-" + first, SENSOR, "zeek.conn", first, "성립한 연결", "DIRECT",
        PriorityHuntCorrelator.eventOrigin(SENSOR, "wire-" + first, first));
    var evidence = new ArrayList<>(List.of(wire,
        new Evidence("notice-" + first, SENSOR, "zeek.notice", first.plusSeconds(1), "같은 연결의 경고",
            "DERIVED", wire.originId()),
        new Evidence("baseline-" + first, SENSOR, "history.baseline", first, "이전 방문 조회",
            "CONTEXT", "zeek.history:" + baselineEnd)));
    if (explained) {
      Instant prior = first.minus(2, ChronoUnit.HOURS);
      evidence.add(new Evidence("late-visit", SENSOR, "activity.explained", prior, "원본 연결에서 이전 방문 확인",
          "COUNTEREVIDENCE", PriorityHuntCorrelator.eventOrigin(SENSOR, "late-visit", prior)));
    }
    return new Match("same-router-and-service", "주기적 외부 통신", null, null, "10.1.1.7", DESTINATION,
        SENSOR, explained ? "P3" : "P2", explained ? "LOW" : "MEDIUM", first, last, 20,
        List.of("20개 연결의 관측 구간"), List.of(), evidence, List.of(wire.id()), PriorityHuntNovelDetector.KIND,
        "ip", DESTINATION, "UNKNOWN", List.of());
  }
}
