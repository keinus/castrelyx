package org.castrelyx.manager.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.castrelyx.manager.auth.LocalAuthProvider;
import org.castrelyx.manager.auth.Role;
import org.castrelyx.manager.hunt.v2.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:priority-cases;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "manager.hunt.priority-enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PriorityHuntControllerTest {
  private static final String BASE = "/api/security/hunt/v2/priority-cases";
  private static final Instant START = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired LocalAuthProvider auth;
  @Autowired JdbcTemplate db;
  @Autowired PriorityHuntStore store;
  @Autowired HuntRetention retention;

  @BeforeEach
  void resetQueue() {
    db.update("delete from hunt_priority_cases where merged_into is null");
    db.update("update hunt_priority_state set scan_status='WAITING',scan_message='',last_attempt_at=null,last_success_at=null where id=1");
  }

  private Cookie login(Role role) {
    var user = auth.createLocalUser("priority-" + UUID.randomUUID(), "fixture-password", "tester", role);
    return new Cookie(AuthController.SESSION_COOKIE, auth.createSession(user));
  }

  @Test
  void viewerCanReadQueueBeforeAnySuccessfulScan() throws Exception {
    var response = mvc.perform(get(BASE).cookie(login(Role.VIEWER))).andReturn().getResponse();
    assertThat(response.getStatus()).isEqualTo(200);
    JsonNode queue = json.readTree(response.getContentAsByteArray());
    assertThat(queue.path("status").asText()).isEqualTo("WAITING");
    assertThat(queue.path("lastSuccessAt").isNull()).isTrue();
    assertThat(queue.path("cases").isArray()).isTrue();
  }

  private PriorityHunt.Match match(String group, String uid, int from, int to, String... ids) {
    return matchWithIndicator(group, uid, from, to,
        new PriorityHunt.Evidence("ioc", "feed", "indicator.ip", START, "indicator summary"), ids);
  }

  private PriorityHunt.Match matchWithIndicator(String group, String uid, int from, int to,
      PriorityHunt.Evidence indicator, String... ids) {
    var evidence = new ArrayList<PriorityHunt.Evidence>();
    evidence.add(new PriorityHunt.Evidence(ids[0], "edge", "zeek.conn", START.plusSeconds(from), "wire summary"));
    evidence.add(indicator);
    if (uid != null) {
      evidence.add(new PriorityHunt.Evidence(uid, "agent", "process.network", START.plusSeconds(to), "process summary"));
      evidence.add(new PriorityHunt.Evidence(uid, "manager", "OPERATIONAL_ALERT", START.plusSeconds(to), "alert summary"));
    }
    return new PriorityHunt.Match(group, "주기적인 외부 연결", uid, uid, "10.0.0.9", "8.8.8.8",
        "edge", uid == null ? "P2" : "P1", uid == null ? "MEDIUM" : "HIGH", START.plusSeconds(from),
        START.plusSeconds(to), ids.length, List.of("지표 일치"), List.of(), evidence, List.of(ids));
  }

  private void publish(int offset, PriorityHunt.Match... matches) {
    store.publish(START.plusSeconds(offset), new PriorityHunt.Scan("READY", "완료", List.of(matches)));
  }

  @Test
  void mergesTwoDetectorGroupsOnlyOnIndependentDirectEventIdentityAndConfirmedAsset() {
    var routerEvent = new PriorityHunt.Evidence("shared-wire","router","zeek.conn",START,"wire");
    var hostEvent = new PriorityHunt.Evidence("host-event","endpoint","process.network",START,"agent");
    var a = match("periodic", "machine", 0, 20, "flow").withEvidence(List.of(routerEvent,hostEvent),List.of());
    var b = match("direct", "machine", 0, 20, "flow")
        .describe("DIRECT_IP","ip","8.8.8.8","CONFIRMED", List.of())
        .withEvidence(List.of(new PriorityHunt.Evidence("shared-wire","router","zeek.conn",START,"wire",
            "DIRECT","router:shared-wire:" + START)),List.of());
    var weak = match("weak", "machine", 0, 20, "other").describe("DOMAIN_IOC","domain","example.test","CONFIRMED",List.of())
        .withEvidence(List.of(new PriorityHunt.Evidence("alert","manager","alert",START,"derived","DERIVED",routerEvent.originId())),List.of());
    publish(30,a);
    String id = store.list(null).cases().getFirst().id();
    publish(40,b,weak);
    var queue = store.list("machine");
    assertThat(queue.cases()).hasSize(2);
    var merged = queue.cases().stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow();
    assertThat(merged.match().evidence()).extracting(PriorityHunt.Evidence::source).containsExactlyInAnyOrder("router","endpoint");
    var weakItem = queue.cases().stream().filter(item -> !item.id().equals(id)).findFirst().orElseThrow();
    assertThat(weakItem.match().subject()).isEqualTo("example.test");
    assertThat(weakItem.match().detectionKind()).isEqualTo("DOMAIN_IOC");
    assertThat(weakItem.relatedCaseIds()).containsExactly(id);
    assertThat(merged.relatedCaseIds()).containsExactly(weakItem.id());
    publish(50,a,b);
    assertThat(store.list(null).cases()).hasSize(2);
    var untrusted = match("nat",null,0,20,"wire").describe("OTHER","ip","8.8.8.8","AMBIGUOUS",List.of("machine","another"))
        .withEvidence(List.of(routerEvent),List.of());
    publish(60,untrusted);
    assertThat(store.list(null).cases()).hasSize(3);
    assertThat(store.list("machine").cases()).hasSize(2);
    assertThat(store.list(null).cases()).filteredOn(i -> "AMBIGUOUS".equals(i.match().attribution()))
        .singleElement().satisfies(i -> assertThat(i.match().candidateAssets()).containsExactlyInAnyOrder("machine","another"));
  }

  @Test
  void absorbsGenericWireReceiptOnlyWhenThePeriodicDetectorObservedThatSameRouterEvent() {
    var periodic = match("group","host",0,30,"wire");
    var generic = match("group",null,0,30,"wire").describe("IOC_OBSERVATION","ip","8.8.8.8","UNKNOWN",List.of());
    var separate = match("group",null,40,60,"unrelated-wire")
        .describe("IOC_OBSERVATION","ip","8.8.8.8","UNKNOWN",List.of());
    publish(80,generic,periodic);
    var socket = periodic.evidence().stream().filter(e -> e.kind().equals("process.network")).findFirst().orElseThrow();
    var endpointMatch = match("endpoint-group","host",0,30,"agent-event")
        .describe("IOC_OBSERVATION","ip","8.8.8.8","CONFIRMED",List.of()).withEvidence(List.of(socket),List.of());
    publish(85,endpointMatch);
    var folded = store.list(null).cases();
    assertThat(folded).hasSize(1);
    assertThat(folded.getFirst().match().detectionKind()).isEqualTo("IP_PERIODIC");
    assertThat(folded.getFirst().match().flowCount()).isOne();
    assertThat(folded.getFirst().match().evidence()).contains(socket);
    publish(90,separate);
    assertThat(store.list(null).cases()).hasSize(2);
    assertThat(store.list("host").cases()).hasSize(1);
  }

  @Test
  void directlyCorroboratedEndpointEventReplacesItsPriorContextReceipt() {
    var match = match("account","host",0,30,"wire").describe("ACCOUNT_SEQUENCE","account","user","CONFIRMED",List.of());
    var contextual = new PriorityHunt.Evidence("net","endpoint","process.network",START,"same network event","CONTEXT","parent");
    var direct = new PriorityHunt.Evidence("net","endpoint","process.network",START,"session verified","DIRECT","parent");
    publish(80,match.withEvidence(List.of(contextual),List.of()));
    publish(90,match.withEvidence(List.of(direct),List.of()));
    publish(100,match.withEvidence(List.of(contextual),List.of()));
    assertThat(store.list(null).cases().getFirst().match().evidence()).containsExactly(direct);
  }

  @Test
  void republishesAssetOrPriorityChangeOnlyOnceAndRetainsCoverageDuringDelayedOrFailedRuns() {
    var ready = new PriorityHunt.Coverage("IP","READY","수신",START);
    store.publish(START.plusSeconds(30),new PriorityHunt.Scan("READY","완료",List.of(match("g",null,0,20,"one")),List.of(ready)));
    var promoted = match("g","asset",0,20,"one");
    publish(40,promoted);
    publish(50,promoted);
    var item = store.list(null).cases().getFirst();
    assertThat(item.changeReason()).contains("영향 자산", "우선순위 상승");
    assertThat(item.changedAt()).isEqualTo(START.plusSeconds(40));
    var lane = new PriorityHunt.Coverage("IP","DELAYED","입력 지연",null);
    store.publish(START.plusSeconds(70),new PriorityHunt.Scan("DELAYED","지연",List.of(),List.of(lane)));
    var queue = store.list(null);
    assertThat(queue.lastSuccessAt()).isEqualTo(START.plusSeconds(50));
    assertThat(queue.coverage()).containsExactly(new PriorityHunt.Coverage("IP","DELAYED","입력 지연",START));
    store.publish(START.plusSeconds(80),new PriorityHunt.Scan("FAILED","확인 실패",List.of()));
    assertThat(store.list(null).coverage()).singleElement().satisfies(failed -> {
      assertThat(failed.status()).isEqualTo("FAILED");
      assertThat(failed.lastObservationAt()).isEqualTo(START);
    });
    store.publish(START.plusSeconds(90),new PriorityHunt.Scan("READY","완료",List.of(),List.of(ready)));
    store.publish(START.plusSeconds(100),new PriorityHunt.Scan("FAILED","양쪽 입력 확인 실패",List.of()));
    assertThat(store.list(null).coverage().getFirst().status()).isEqualTo("FAILED");
  }

  @Test
  void overlappingAndLateScansKeepIdsAndCountDistinctFlowsAcrossWindows() {
    publish(600, match("group", null, 0, 400, "first", "shared"));
    String id = store.list(null).cases().getFirst().id();
    var newer = match("group", "AssetA", 300, 700, "shared", "new");
    publish(800, newer);
    publish(810, newer);
    publish(812, match("group", null, -100, 80, "older", "first"));
    var matches = store.list("AssetA").cases();
    assertThat(matches).hasSize(1);
    assertThat(matches.getFirst().id()).isEqualTo(id);
    assertThat(matches.getFirst().match().flowCount()).isEqualTo(4);
    assertThat(matches.getFirst().match().gaps()).anyMatch(gap -> gap.contains("여러 탐지 구간"));
    assertThat(matches.getFirst().match().firstSeenAt()).isEqualTo(START.minusSeconds(100));
    assertThat(matches.getFirst().match().lastSeenAt()).isEqualTo(START.plusSeconds(700));
    assertThat(store.list("asseta").cases()).isEmpty();
    publish(4000, match("group", null, 3000, 3200, "separate"));
    assertThat(store.list(null).cases()).hasSize(2);
    assertThat(store.list(null).cases().getFirst().id()).isEqualTo(id);
  }

  @Test
  void overlappingIndicatorRevisionsRemainDistinctInQueueAndPinnedEvidence() throws Exception {
    var initial = new PriorityHunt.Evidence("ioc", "feed", "indicator.ip", START, "신뢰도 65");
    var edited = new PriorityHunt.Evidence("ioc", "feed", "indicator.ip", START, "신뢰도 85");
    var reacquired = new PriorityHunt.Evidence("ioc", "feed", "indicator.ip", START.plusSeconds(20), "신뢰도 85");
    publish(100, matchWithIndicator("group", "asset", 0, 70, initial, "wire"));
    publish(110, matchWithIndicator("group", null, 5, 80, edited, "wire"));
    var finalWindow = matchWithIndicator("group", null, 10, 90, reacquired, "wire");
    publish(120, finalWindow);
    publish(130, finalWindow);

    var item = store.list(null).cases().getFirst();
    assertThat(item.match().evidence()).filteredOn(e -> e.kind().equals("indicator.ip"))
        .containsExactlyInAnyOrder(initial, edited, reacquired);
    assertThat(item.match().evidence()).filteredOn(e -> e.kind().equals("zeek.conn"))
        .extracting(PriorityHunt.Evidence::at).containsExactlyInAnyOrder(START,START.plusSeconds(5),START.plusSeconds(10));
    var user = auth.createLocalUser("revision-" + UUID.randomUUID(), "fixture-password", "tester", Role.OPERATOR);
    String investigation = store.investigate(item.id(), user);
    String pinned = db.queryForObject("select snapshot_json from hunt_evidence where investigation_id=?",
        String.class, investigation);
    var evidence = json.readTree(pinned).path("candidate").path("evidence");
    assertThat(evidence).contains(json.valueToTree(initial), json.valueToTree(edited), json.valueToTree(reacquired));

    for (int i = 0; i < 8; i++) {
      var revision = new PriorityHunt.Evidence("ioc", "feed", "indicator.ip", START.plusSeconds(30 + i),
          "개정 " + i);
      publish(140 + i, matchWithIndicator("group", null, 10, 90, revision, "wire"));
    }
    var sample = store.list(null).cases().getFirst().match().evidence();
    assertThat(sample).filteredOn(e -> e.kind().equals("indicator.ip")).hasSize(8)
        .extracting(PriorityHunt.Evidence::summary).contains("개정 7");
  }

  @Test
  void lateBridgeRevokesBothConflictingAssetAttributionsAndRetainsAnExistingInvestigation() {
    publish(6000, match("group", "a", 0, 100, "a"), match("group", "b", 3600, 3800, "b"));
    var user = auth.createLocalUser("bridge-" + UUID.randomUUID(), "fixture-password", "tester", Role.OPERATOR);
    String first = store.list("a").cases().getFirst().id(), second = store.list("b").cases().getFirst().id();
    String investigation = store.investigate(second, user);
    publish(6010, match("group", null, 1800, 1850, "bridge"));
    var queue = store.list(null);
    assertThat(queue.cases()).hasSize(1);
    var joined = queue.cases().getFirst();
    assertThat(joined.id()).isEqualTo(first);
    assertThat(joined.match().priority()).isEqualTo("P2");
    assertThat(joined.match().assetUid()).isNull();
    assertThat(joined.match().evidence()).extracting(PriorityHunt.Evidence::kind)
        .doesNotContain("process.network", "OPERATIONAL_ALERT");
    assertThat(store.investigate(first, user)).isEqualTo(investigation);
    assertThat(store.investigate(second, user)).isEqualTo(investigation);
    publish(6020, match("group", "a", 0, 100, "a"));
    assertThat(store.list("a").cases()).isEmpty();
    assertThat(store.list("b").cases()).isEmpty();
  }

  @Test
  void failuresRetainLastSuccessfulScanAndOldCasesExpire() {
    publish(100, match("group", null, 0, 90, "wire"));
    for (String status : List.of("FAILED", "NEEDS_CONFIGURATION")) {
      store.publish(START.plusSeconds(200), new PriorityHunt.Scan(status, "입력 없음", List.of()));
      var queue = store.list(null);
      assertThat(queue.status()).isEqualTo(status);
      assertThat(queue.lastSuccessAt()).isEqualTo(START.plusSeconds(100));
      assertThat(queue.lastAttemptAt()).isEqualTo(START.plusSeconds(200));
      assertThat(queue.cases()).hasSize(1);
    }
    publish(31 * 86400, match("group", null, 0, 90, "wire"));
    assertThat(store.list(null).cases()).isEmpty();
  }

  @Test
  void failedBatchDoesNotLeavePartialCasesOrAdvanceTheCheckpoint() {
    publish(10, match("old", null, 0, 1, "original"));
    assertThatThrownBy(() -> publish(20, match("valid", "a", 3, 4, "before-failure"),
        match("x".repeat(65), null, 5, 6, "after-failure")))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    var queue = store.list(null);
    assertThat(queue.lastSuccessAt()).isEqualTo(START.plusSeconds(10));
    assertThat(queue.cases()).hasSize(1);
    assertThat(queue.cases().getFirst().match().groupKey()).isEqualTo("old");
  }

  @Test
  void hourlyCleanupExpiresCasesAndKeepsTheIndependentPrivateInvestigationAndEvidence() {
    publish(10, match("old", null, 0, 1, "original"));
    String id = store.list(null).cases().getFirst().id();
    var user = auth.createLocalUser("expiry-" + UUID.randomUUID(), "fixture-password", "tester", Role.OPERATOR);
    String investigation = store.investigate(id, user);
    db.update("update hunt_priority_cases set last_seen_at=? where id=?",
        java.sql.Timestamp.from(START.minusSeconds(31L * 86400)), id);
    retention.expire();
    assertThat(db.queryForObject("select count(*) from hunt_priority_cases where id=?", Integer.class, id)).isZero();
    assertThat(db.queryForObject("select count(*) from hunt_resources where id=?", Integer.class, investigation)).isOne();
    assertThat(db.queryForObject("select count(*) from hunt_evidence where investigation_id=?", Integer.class, investigation)).isOne();
  }

  @Test
  void stalledSuccessfulScannerDisplaysItsLastResultsAsPartial() {
    publish(-86400, match("group", null, -86600, -86500, "wire"));
    var queue = store.list(null);
    assertThat(queue.status()).isEqualTo("DELAYED");
    assertThat(queue.message()).contains("자동 분석 갱신 지연");
    assertThat(queue.lastSuccessAt()).isEqualTo(START.minusSeconds(86400));
    assertThat(queue.cases()).hasSize(1);
  }

  @Test
  void limitedQueueIsScopedBeforeLimitAndReportsOmittedCases() {
    for (int i = 0; i < 101; i++)
      publish(5000, match("group-" + i, "asset-" + i, i, i + 1, "wire"));
    var queue = store.list(null);
    assertThat(queue.cases()).hasSize(100);
    assertThat(queue.message()).contains("100");
    assertThat(queue.cases().getFirst().match().assetUid()).isEqualTo("asset-100");
    assertThat(store.list("asset-0").cases()).hasSize(1);
    assertThat(store.list("asset-0").message()).doesNotContain("100");
    publish(5010,match("historical", "newly-affected", -300, -200, "older-observation"));
    assertThat(store.list(null).cases().getFirst().match().assetUid()).isEqualTo("newly-affected");
  }

  private String csrf(Cookie actor) throws Exception {
    var session = mvc.perform(get("/api/security/hunt/v2/session").cookie(actor)).andReturn().getResponse();
    return json.readTree(session.getContentAsByteArray()).path("csrfToken").asText();
  }

  private String open(String path, Cookie actor, String token) throws Exception {
    var response = mvc.perform(post(path).cookie(actor).header("X-Hunt-CSRF", token)).andReturn().getResponse();
    assertThat(response.getStatus()).isEqualTo(200);
    return json.readTree(response.getContentAsByteArray()).path("id").asText();
  }

  @Test
  void duplicateOperatorClicksCreateOnePrivateInvestigationWithAnImmutableVerifiedSnapshot() throws Exception {
    publish(100, match("group", "a", 0, 90, "wire-internal-id"));
    String id = store.list(null).cases().getFirst().id();
    String path = BASE + "/" + id + "/investigation";
    Cookie viewer = login(Role.VIEWER), operator = login(Role.OPERATOR), admin = login(Role.ADMIN);
    var publicQueue = mvc.perform(get(BASE).cookie(viewer)).andReturn().getResponse();
    assertThat(publicQueue.getContentAsString()).doesNotContain("flowIds");
    assertThat(mvc.perform(post(path).cookie(operator)).andReturn().getResponse().getStatus()).isEqualTo(403);
    assertThat(mvc.perform(post(path).cookie(viewer).header("X-Hunt-CSRF", csrf(viewer))).andReturn().getResponse().getStatus()).isEqualTo(403);
    String token = csrf(operator);
    var start = new CountDownLatch(1);
    Callable<String> click = () -> { start.await(); return open(path, operator, token); };
    String investigation;
    try (var pool = Executors.newFixedThreadPool(2)) {
      var left = pool.submit(click);
      var right = pool.submit(click);
      start.countDown();
      investigation = left.get(10, TimeUnit.SECONDS);
      assertThat(right.get(10, TimeUnit.SECONDS)).isEqualTo(investigation);
    }
    assertThat(open(path, admin, csrf(admin))).isNotEqualTo(investigation);
    String res = "/api/security/hunt/v2/resources/investigation/" + investigation;
    assertThat(mvc.perform(get(res).cookie(admin)).andReturn().getResponse().getStatus()).isEqualTo(403);
    var item = json.readTree(mvc.perform(get(res).cookie(operator)).andReturn().getResponse().getContentAsByteArray());
    assertThat(item.path("shared").asBoolean()).isFalse();
    assertThat(item.path("version").asInt()).isEqualTo(2);
    assertThat(item.path("body").path("verdict").asText()).isEqualTo("UNDETERMINED");
    publish(200, match("group", "b", 30, 150, "later"));
    String evidence = "/api/security/hunt/v2/investigations/" + investigation + "/evidence";
    var proof = json.readTree(mvc.perform(get(evidence).cookie(operator)).andReturn().getResponse().getContentAsByteArray());
    assertThat(proof.toString()).contains("wire-internal-id", "priorityCaseId").doesNotContain("later");
    String snapshot = db.queryForObject("select snapshot_json from hunt_evidence where investigation_id=?", String.class, investigation);
    String digest = db.queryForObject("select sha256 from hunt_evidence where investigation_id=?", String.class, investigation);
    assertThat(HuntWorkspace.hash(snapshot)).isEqualTo(digest);
    db.update("update hunt_evidence set snapshot_json='{}' where investigation_id=?", investigation);
    assertThat(mvc.perform(get(evidence).cookie(operator)).andReturn().getResponse().getStatus()).isEqualTo(409);
  }
}
