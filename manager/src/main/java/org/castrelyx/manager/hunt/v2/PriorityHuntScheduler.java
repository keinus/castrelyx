package org.castrelyx.manager.hunt.v2;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.castrelyx.manager.asset.Asset;
import org.castrelyx.manager.asset.AssetService;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import static org.castrelyx.manager.hunt.v2.PriorityHunt.*;
import static org.castrelyx.manager.hunt.v2.PriorityHuntRanges.*;

@Component
public class PriorityHuntScheduler {
  private static final Duration WINDOW = Duration.ofMinutes(30);
  private static final Duration FRESHNESS = Duration.ofMinutes(15);
  private static final Duration LIVE_LOOKBACK = Duration.ofMinutes(35);
  private static final Duration LEGACY_SLOT_INTERVAL = Duration.ofMinutes(10);
  private static final int LEGACY_SLOTS = (int)(HISTORY.toSeconds()/NORMAL_STEP) + 1;
  // A warning can follow its wire by 30 minutes; retain the full periodic window on either side.
  private static final Duration NOVEL_OVERLAP = WINDOW.multipliedBy(2);
  private static final Duration NOVEL_LOOKBACK = LIVE_LOOKBACK.plus(WINDOW);
  private static final Duration MAX_CATCHUP = Duration.ofHours(2);
  static final String ACCOUNT_SCOPE = HuntWorkspace.hash("priority-account-sequence-v2");
  static final String NOVEL_SCOPE = HuntWorkspace.hash("priority-new-destination-periodic-v2");
  static final String FIREWALL_SCOPE = HuntWorkspace.hash("priority-firewall-access-v1");
  private static final int INDICATOR_BATCH = 100;
  private final PriorityHuntIntel intel;
  private final PriorityHuntTelemetry telemetry;
  private final PriorityHuntNovelTelemetry novelTelemetry;
  private final PriorityHuntFirewall firewall;
  private final HuntFollowUps followUps;
  private final PriorityHuntSourceLedger ledger;
  private final PriorityHuntBindingConflicts bindingConflicts;
  private final PriorityHuntStore store;
  private final PriorityHuntAlertContext alerts;
  private final PriorityHuntRanges ranges;
  private final PriorityHuntAttribution attribution;
  private final PriorityHuntRouterNotices notices;
  private final AssetService assets;
  private final ObjectMapper json;
  private final Clock clock;
  private final boolean enabled;
  private final ExecutorService executor = Executors.newSingleThreadExecutor(
      Thread.ofPlatform().daemon(true).name("priority-hunt").factory());
  private final AtomicBoolean running = new AtomicBoolean();

  PriorityHuntScheduler(PriorityHuntIntel intel, PriorityHuntTelemetry telemetry, PriorityHuntNovelTelemetry novelTelemetry,
      PriorityHuntFirewall firewall, HuntFollowUps followUps, PriorityHuntSourceLedger ledger, PriorityHuntBindingConflicts bindingConflicts,
      PriorityHuntStore store, PriorityHuntAlertContext alerts, PriorityHuntRanges ranges,
      PriorityHuntAttribution attribution, PriorityHuntRouterNotices notices,
      AssetService assets, ObjectMapper json, Clock clock,
      @Value("${manager.hunt.priority-enabled:true}") boolean enabled) {
    this.intel = intel;
    this.telemetry = telemetry;
    this.novelTelemetry = novelTelemetry;
    this.firewall = firewall;
    this.followUps = followUps;
    this.ledger = ledger;
    this.bindingConflicts = bindingConflicts;
    this.store = store;
    this.alerts = alerts;
    this.ranges = ranges;
    this.attribution = attribution;
    this.notices = notices;
    this.assets = assets;
    this.json = json;
    this.clock = clock;
    this.enabled = enabled;
  }

  @Scheduled(fixedDelayString = "${manager.hunt.priority-interval-ms:60000}",
             initialDelayString = "${manager.hunt.priority-initial-delay-ms:15000}")
  public void tick() {
    if (!enabled || !running.compareAndSet(false, true)) return;
    executor.execute(() -> {
      try {
        runOnce(clock.instant());
      } catch (RuntimeException e) {
        LoggerFactory.getLogger(getClass()).warn("Priority hunt worker could not persist its cycle", e);
      } finally {
        running.set(false);
      }
    });
  }

  @PreDestroy public void close() { executor.shutdownNow(); }

  @EventListener(ApplicationReadyEvent.class)
  public void reportDisabled() {
    if (!enabled) store.markDisabled();
  }

  private record Scope(Window window, List<Indicator> indicators) {
    boolean activity() { return ACCOUNT_SCOPE.equals(window.id()); }
    String detector() { return activity() ? "ACCOUNT_SEQUENCE" : "IOC_OBSERVATION"; }
    Coverage measured(Coverage coverage) {
      return activity() ? coverage : coverage.withIndicators(indicators.stream()
          .map(i -> HuntWorkspace.hash(i.type() + "\0" + i.value())).distinct().toList());
    }
  }
  private record Result(Window next, Coverage coverage, List<Match> matches, List<Coverage> history) {
    Result(Window next,Coverage coverage,List<Match> matches) { this(next,coverage,matches,List.of()); }
  }
  private record Inventory(List<Asset> assets, Sources sources, List<Binding> bindings,
                           List<PriorityHuntBindingConflicts.Interval> conflicts, boolean missingHistory) {}
  private record Replay(Instant before, Instant floor, Instant finished, int seconds, boolean incomplete,
                        Span pending, Instant fullScheduledAt) {}
  private record Recheck(String scope,PriorityHuntSourceLedger.Retry range,Coverage result,List<Match> matches) {}

  void runOnce(Instant now) {
    String token = ranges.claim(now);
    if (token == null) return;
    try {
      var windows = ranges.windows();
      var inventory = ranges.snapshot(() -> {
        var sources = ranges.sources();
        var bindings = new ArrayList<>(sources.agents());
        var history = attribution.bindingHistory(now.minus(HISTORY), now);
        bindings.addAll(history.bindings());
        return new Inventory(assets.listAssets(),sources,bindings,bindingConflicts.activeDuring(now.minus(HISTORY),now),history.truncated());
      });
      var activity = new Scope(windows.getOrDefault(ACCOUNT_SCOPE, Window.fresh(ACCOUNT_SCOPE)), List.of());
      Intel loaded = loadIntel(now);
      var checked = new ArrayList<Match>();
      var results = List.of(evaluate(activity, inventory, now, List.of()),
          behavior(windows.getOrDefault(FIREWALL_SCOPE, Window.fresh(FIREWALL_SCOPE)), inventory, loaded, now, checked),
          behavior(windows.getOrDefault(NOVEL_SCOPE, Window.fresh(NOVEL_SCOPE)), inventory, loaded, now, checked),
          indicators(windows, inventory, now, loaded));
      var lanes = results.stream().map(Result::coverage).toList();
      String status = overall(lanes);
      var matches = new ArrayList<>(results.stream().flatMap(r -> r.matches().stream()).toList());
      String message = String.join(" ", lanes.stream().map(Coverage::message).toList());
      var measurements = new ArrayList<>(lanes);
      results.forEach(result -> measurements.addAll(result.history()));
      var retried = retrySource(results,inventory,loaded,now);
      if (retried != null) {
        if (retried.result() != null) measurements.add(retried.result());
        matches.addAll(retried.matches());
      }
      if (!inventory.conflicts().isEmpty()) {
        matches.addAll(bindingConflicts.previouslyConfirmed(inventory.conflicts(),now));
        matches.replaceAll(match -> bindingConflicts.assess(match,inventory.conflicts()));
        if (matches.stream().anyMatch(m -> "AMBIGUOUS".equals(m.attribution())) && "FAILED".equals(status)) {
          status = "PARTIAL";
          message += " 저장한 관측과 자산 귀속의 충돌을 확인했습니다.";
        }
      }
      var scan = new Scan(status,message,matches,lanes,measurements);
      ranges.finish(token, () -> {
        store.publish(now, scan);
        followUps.markPriorVisitsChecked(checked, now);
        for (Result r : results) if (r.next() != null) {
          ranges.save(r.next());
          var intervals = new ArrayList<>(List.of(r.coverage()));
          intervals.addAll(r.history());
          ledger.record(r.next().id(),now,intervals);
        }
        if (retried != null) ledger.retried(retried.scope(),retried.range(),now,retried.result());
      });
    } catch (RuntimeException e) {
      // Keep the last good cases and the previous completed checkpoints together.
      LoggerFactory.getLogger(getClass()).warn("Priority hunt cycle failed ({})", e.getClass().getSimpleName());
      ranges.finish(token, () -> store.publish(now, new Scan("FAILED",
          "자동 분석 결과를 저장하지 못했습니다. 마지막 성공 결과를 유지합니다.", List.of())));
    }
  }

  private Intel loadIntel(Instant now) {
    try { return intel.load(now); }
    catch (RuntimeException e) {
      return new Intel(List.of(), true, "위협 지표를 읽지 못했습니다.");
    }
  }

  private Recheck retrySource(List<Result> results, Inventory inventory, Intel intel, Instant now) {
    // Reserve the extra historical read for after every live lane. Rotate the first lane across ticks.
    int start = Math.floorMod(now.getEpochSecond() / 60,results.size());
    for (int index = 0; index < results.size(); index++) {
      Window window = results.get((start + index) % results.size()).next();
      if (window == null) continue;
      String id = window.id();
      var retry = ledger.retry(id,now);
      if (retry == null) continue;
      Duration context = NOVEL_SCOPE.equals(id) ? NOVEL_OVERLAP : WINDOW;
      Instant floor = now.minus(HISTORY).plus(NOVEL_SCOPE.equals(id) ? Duration.ofDays(7) : Duration.ZERO);
      Instant from = later(floor,retry.from().minus(context));
      Instant end = retry.until().plus(WINDOW);
      Instant until = end.isAfter(now) ? now : end;
      try {
        if (NOVEL_SCOPE.equals(id) || FIREWALL_SCOPE.equals(id)) {
          boolean network = NOVEL_SCOPE.equals(id);
          var data = readBehavior(network,inventory,intel,from,until,now,retry.source());
          var measured = behaviorMeasurement(network ? PriorityHuntNovelDetector.KIND : "FIREWALL_ACCESS",
              data,inventory,from,until,network);
          return new Recheck(id,retry,measured,network ? attribution.resolve(data.matches()) : data.matches());
        }
        Scope scope = ACCOUNT_SCOPE.equals(id) ? new Scope(window,List.of())
            : scopes(intel.indicators(),Map.of()).stream().filter(s -> id.equals(s.window().id())).findFirst().orElseThrow();
        var data = scope.activity() ? telemetry.readActivity(from,until,now,retry.source())
            : telemetry.readIndicators(from,until,now,scope.indicators(),retry.source());
        var matches = data.truncated() && data.clippedSources().isEmpty() ? List.<Match>of()
            : attribution.resolve(detect(scope,data,inventory,now,new ArrayList<>()));
        var sources = telemetrySources(scope,inventory,data,until);
        boolean partial = data.truncated() || data.coverageTruncated() || sources.stream().anyMatch(s -> !"READY".equals(s.status()));
        var measured = new Coverage(scope.detector(),partial ? "PARTIAL" : "READY","보류된 수집원 구간 재분석",
            scope.activity() ? data.lastAgentAt() : latest(data.lastAgentAt(),data.lastRouterAt()),from,until,
            data.examined(),data.truncated() ? null : candidates(matches),sources);
        return new Recheck(id,retry,scope.measured(measured),matches);
      } catch (RuntimeException failure) {
        LoggerFactory.getLogger(getClass()).warn("Deferred source interval read failed ({})",failure.getClass().getSimpleName());
        return new Recheck(id,retry,null,List.of());
      }
    }
    return null;
  }

  private Result indicators(Map<String, Window> windows, Inventory inventory, Instant now, Intel loaded) {
    if (loaded.indicators().isEmpty()) {
      return loaded.partial() ? unavailable("FAILED", loaded.message())
          : unavailable("NEEDS_CONFIGURATION", "활성 IP·도메인·SHA-256 위협 지표가 없습니다. 규칙·운영에서 등록할 수 있습니다.");
    }
    var scopes = scopes(loaded.indicators(), windows);
    var chosen = scopes.stream().min(Comparator.comparing(s -> s.window().attempt())).orElseThrow();
    var notes = new ArrayList<String>();
    if (loaded.partial()) notes.add(loaded.message());
    if (scopes.stream().map(Scope::window).filter(w -> !w.id().equals(chosen.window().id()))
        .anyMatch(w -> !w.covered() || w.before() != null || w.pending() != null || w.incomplete() || w.liveUntil() == null
            || w.liveUntil().isBefore(now.minus(FRESHNESS)))) {
      notes.add("다른 위협 지표 묶음의 분석이 대기 중이거나 일부 자료가 부족합니다.");
    }
    return evaluate(chosen, inventory, now, notes);
  }

  private record BehaviorData(List<Match> matches, boolean limited, boolean historyMissing, Instant observed,
                              long scanned, Map<String,Instant> sources, long sensorNotices, long excludedLocal,
                              Set<String> missingHistorySources) {}

  private BehaviorData readBehavior(boolean network, Inventory inventory, Intel intel, Instant from, Instant until, Instant now) {
    return readBehavior(network,inventory,intel,from,until,now,null);
  }

  private BehaviorData readBehavior(boolean network, Inventory inventory, Intel intel, Instant from, Instant until, Instant now,
                                    String source) {
    if (network) {
      var live = source == null ? novelTelemetry.read(from,until,now) : novelTelemetry.read(from,until,now,source);
      var sources = new TreeMap<String,Instant>();
      live.sources().forEach((id,seen) -> sources.put("SECURITY_ROUTER:" + id,seen));
      return new BehaviorData(PriorityHuntNovelDetector.correlate(live.flows(),intel.indicators(),now),
          live.limited(),live.historyMissing(),live.lastRouterAt(),live.scanned(),sources,live.sensorNotices(),
          live.excludedLocal(),live.missingHistorySources());
    }
    var live = source == null ? firewall.inspect(from,until,now,inventory.assets(),inventory.bindings())
        : firewall.inspect(from,until,now,inventory.assets(),inventory.bindings(),source);
    return new BehaviorData(live.matches(),live.limited(),false,live.lastObservationAt(),live.scanned(),live.sources(),0,0,Set.of());
  }

  private Result behavior(Window prior, Inventory inventory, Intel intel, Instant now, List<Match> checked) {
    boolean network = NOVEL_SCOPE.equals(prior.id());
    String kind = network ? PriorityHuntNovelDetector.KIND : "FIREWALL_ACCESS";
    String label = network ? "신규 목적지 통신" : "방화벽 차단 후 접근";
    Duration overlap = network ? NOVEL_OVERLAP : LIVE_LOOKBACK;
    Instant oldest = now.minus(HISTORY).plus(network ? Duration.ofDays(7).plus(overlap) : overlap);
    Instant cursor = prior.liveUntil() == null ? null : later(oldest,prior.liveUntil());
    Instant liveFrom = now.minus(network ? NOVEL_LOOKBACK : LIVE_LOOKBACK);
    boolean catchup = cursor != null && cursor.isBefore(now.minus(WINDOW));
    if (!catchup && cursor != null && cursor.minus(overlap).isBefore(liveFrom)) liveFrom = cursor.minus(overlap);
    try {
      var live = readBehavior(network,inventory,intel,liveFrom,now,now);
      var notes = new ArrayList<String>();
      var history = new ArrayList<Coverage>();
      var matches = new ArrayList<>(live.matches());
      if (live.limited()) notes.add("조회 한도를 넘은 자료는 다음 구간에서 재확인합니다.");
      if (live.historyMissing()) notes.add("일부 출발지의 이전 7일 기록이 3개 날짜에 미치지 않아 판정을 보류했습니다.");
      if (network && intel.partial()) notes.add("일부 위협 지표와의 중복 여부를 확인할 수 없습니다.");
      if (live.observed() == null) notes.add(network ? "최근 Router 연결 자료가 없습니다." : "현재 구간에 방화벽 수집 자료가 없습니다.");
      boolean stale = live.observed() != null && live.observed().isBefore(now.minus(FRESHNESS));
      var sources = behaviorSources(live,inventory,now,network);
      boolean absent = sources.stream().anyMatch(source -> "WAITING".equals(source.status()));
      if (absent) notes.add("일부 등록 수집원의 최근 자료가 없습니다.");
      stale |= sources.stream().anyMatch(source -> "DELAYED".equals(source.status()));
      if (!network && live.sources().keySet().stream().anyMatch(source -> source.startsWith("SYSLOG:"))
          && live.sources().keySet().stream().noneMatch(source -> source.startsWith("AGENT:") || source.startsWith("SECURITY_ROUTER:")))
        notes.add("차단 이후의 접근을 확인할 인증된 Router·Agent 자료가 없습니다.");
      boolean liveComplete = notes.isEmpty() && !stale;
      Instant next = now;
      Span clippedCatchup = null;
      if (catchup) {
        next = cursor.plus(WINDOW);
        try {
          var missed = readBehavior(network,inventory,intel,cursor.minus(overlap),next,now);
          matches.addAll(missed.matches());
          history.add(behaviorMeasurement(kind,missed,inventory,cursor.minus(overlap),next,network));
          if (!next.isBefore(liveFrom.plus(overlap))) next = now;
          if (missed.limited()) {
            clippedCatchup = Span.of(cursor.minus(overlap),next);
            notes.add("중단 구간 일부가 조회 한도를 넘었습니다.");
          }
          if (next.isBefore(now)) notes.add("중단 중 수집된 기록을 소급 분석하고 있습니다.");
        } catch (RuntimeException failure) {
          next = cursor;
          notes.add("중단 중 수집된 기록을 읽지 못해 다음 주기에 재시도합니다.");
        }
      }
      var pending = Span.union(prior.pending(),clippedCatchup);
      Instant floor = prior.floor(), before = prior.before(), finished = prior.finished(), scheduled = prior.fullScheduledAt();
      int step = prior.seconds();
      boolean incomplete = prior.incomplete();
      if (scheduled == null) {
        floor = now.minus(Duration.ofDays(1));
        before = liveFrom.plus(network ? WINDOW : Duration.ZERO);
        scheduled = now;
        step = 3600;
      }
      if (live.limited()) pending = Span.union(pending,Span.of(liveFrom,now));
      Instant receivedThrough = now;
      if (prior.fullScheduledAt() != null) {
        try {
          Instant since = later(oldest,prior.attempt().minusMillis(1));
          var arrivals = network ? novelTelemetry.late(since,now,liveFrom) : firewall.late(since,now,liveFrom);
          if (arrivals != null) {
            var end = arrivals.last().plus(overlap).plusMillis(1);
            pending = Span.union(pending,Span.of(later(oldest,arrivals.first().minus(overlap)),end.isAfter(now) ? now : end));
          }
        } catch (RuntimeException failure) {
          receivedThrough = prior.attempt();
          notes.add("늦게 들어온 기록의 수신 범위를 다음 주기에 재시도합니다.");
        }
      }
      if (before == null && pending != null) {
        floor = pending.from(); before = pending.until(); pending = null; step = 3600;
      }
      if (before != null && !catchup) {
        Instant lower = later(later(floor,oldest),before.minusSeconds(step));
        if (lower.isBefore(before)) {
          try {
            Instant from = later(oldest,lower.minus(overlap));
            var past = readBehavior(network,inventory,intel,from,before,now);
            matches.addAll(past.matches());
            history.add(behaviorMeasurement(kind,past,inventory,from,before,network));
            if (past.limited() && step > MIN_STEP) {
              step = Math.max(MIN_STEP,step / 2);
            } else {
              incomplete |= past.limited() || past.historyMissing();
              before = lower;
            }
          } catch (RuntimeException failure) {
            notes.add("과거 기록 조회를 다음 주기에 재시도합니다.");
          }
        } else before = lower;
        if (!before.isAfter(later(floor,oldest))) { before = null; finished = now; }
      }
      if (network) {
        try {
          var tracked = followUps.priorVisitCandidates(now.minus(HISTORY),24);
          if (!tracked.isEmpty()) {
            matches.addAll(novelTelemetry.explainPriorVisits(tracked,now));
            checked.addAll(tracked);
          }
        } catch (RuntimeException failure) { notes.add("기존 관측의 과거 방문 이력 확인을 재시도합니다."); }
      }
      String status = notes.isEmpty() ? stale ? "DELAYED" : "READY" : "PARTIAL";
      if (stale) notes.add("마지막 수신이 15분 이상 지연된 수집원이 있습니다.");
      if (notes.isEmpty()) notes.add(network ? "주기적 외부 통신을 이전 방문과 연결 경고에 대조했습니다." : "다중 포트 차단과 이후 30분의 접근 기록을 대조했습니다.");
      if (network && live.excludedLocal() > 0) notes.add("로컬·멀티캐스트 등 제외 " + live.excludedLocal() + "건.");
      if (network && live.sensorNotices() > 0) notes.add("센서 상태 알림 " + live.sensorNotices() + "건.");
      if (before != null || pending != null) notes.add("과거 기록 재분석 진행 중.");
      if (incomplete) notes.add("과거 일부 구간의 자료 또는 조회량에 제한이 있습니다.");
      var coverage = new Coverage(kind,status,label + " · " + String.join(" ",notes),live.observed(),liveFrom,now,
          live.scanned(),live.limited() || live.observed() == null ? null : candidates(live.matches()),sources);
      var saved = new Window(prior.id(),receivedThrough,next,before,floor,finished,step,incomplete,liveComplete,pending,scheduled);
      return new Result(saved,coverage,network && !matches.isEmpty() ? attribution.resolve(matches) : matches,history);
    } catch (RuntimeException failure) {
      LoggerFactory.getLogger(getClass()).warn("Background hunt {} failed",kind,failure);
      return new Result(null,new Coverage(kind,"FAILED",label + " 자료 조회에 실패했습니다. 다음 주기에 재시도합니다.",null),List.of());
    }
  }

  private static long candidates(List<Match> found) {
    return found.stream().filter(match -> !"P3".equals(match.priority())).map(Match::groupKey).distinct().count();
  }

  private static Coverage behaviorMeasurement(String kind,BehaviorData data,Inventory inventory,
                                               Instant from,Instant until,boolean network) {
    var sources = behaviorSources(data,inventory,until,network);
    boolean partial = data.limited() || data.historyMissing() || data.observed() == null
        || sources.stream().anyMatch(s -> !"READY".equals(s.status()));
    return new Coverage(kind,partial ? "PARTIAL" : "READY","과거 기록 재분석",data.observed(),from,until,
        data.scanned(),data.limited() || data.observed() == null ? null : candidates(data.matches()),sources);
  }

  private static List<SourceCoverage> behaviorSources(BehaviorData data, Inventory inventory, Instant until, boolean network) {
    var sources = sourceCoverage(inventory.sources(),data.sources(),Map.of(),Map.of(),until,
        network ? Set.of("SECURITY_ROUTER") : Set.of(),data.limited());
    if (!network || !data.historyMissing()) return sources;
    return sources.stream().map(source -> {
      String id = source.source().substring("SECURITY_ROUTER:".length());
      if (!"READY".equals(source.status()) || !data.missingHistorySources().isEmpty() && !data.missingHistorySources().contains(id))
        return source;
      return new SourceCoverage(source.source(),source.assetUid(),"PARTIAL",source.lastObservationAt(),
          "이 센서의 일부 출발지에서 이전 7일 중 3개 날짜의 방문 기록을 확인하지 못했습니다.");
    }).toList();
  }

  private static List<SourceCoverage> sourceCoverage(Sources known, Map<String,Instant> observed,
      Map<String,Map<String,Instant>> signals, Map<String,String> required, Instant now,
      Set<String> expectedTypes, boolean clipped) {
    var keys = new TreeSet<>(observed.keySet());
    known.registered().forEach((key,since) -> {
      if (since.isBefore(now) && expectedTypes.contains(key.split(":",2)[0])) keys.add(key);
    });
    return keys.stream().map(key -> {
      Instant last = observed.get(key);
      String registration = key.startsWith("AGENT_AUTH:") || key.startsWith("AGENT_INBOUND:")
          ? "AGENT:" + key.substring(key.indexOf(':') + 1) : key;
      var since = known.registered().get(registration);
      var gaps = new ArrayList<String>();
      var available = signals.get(key);
      required.forEach((signal,label) -> {
        if ("ROUTER_FLOW".equals(signal) && !key.startsWith("SECURITY_ROUTER:")) return;
        if (available == null || missingSince(available.get(signal),now.minus(FRESHNESS))) gaps.add(label);
      });
      String status, message;
      if (last == null || since != null && last.isBefore(since)) {
        status = "WAITING"; message = "이 구간에서 수집 자료를 확인하지 못했습니다.";
      } else if (last.isBefore(now.minus(FRESHNESS))) {
        status = "DELAYED"; message = "마지막 자료가 15분 이상 지연되었습니다.";
      } else if (clipped || !gaps.isEmpty()) {
        status = "PARTIAL"; message = clipped ? "조회 한도로 일부 범위만 검사했습니다." : String.join("·",gaps) + " 자료 부족";
      } else {
        status = "READY"; message = "이 구간의 수집 자료를 확인했습니다.";
      }
      return new SourceCoverage(key,known.assets().get(registration),status,last,message);
    }).toList();
  }

  private static Result unavailable(String status, String message) {
    return new Result(null, new Coverage("IOC_OBSERVATION", status, message, null), List.of());
  }

  private Result evaluate(Scope scope, Inventory inventory, Instant now, List<String> extra) {
    Window prior = scope.window();
    try {
      Instant liveFrom = now.minus(LIVE_LOOKBACK);
      if (prior.liveUntil() != null) {
        Instant oldest = now.minus(MAX_CATCHUP);
        if (prior.liveUntil().isBefore(oldest)) liveFrom = oldest;
        else if (prior.liveUntil().minus(WINDOW).isBefore(liveFrom)) liveFrom = prior.liveUntil().minus(WINDOW);
      }
      Telemetry live = read(scope, liveFrom, now, now);
      var notes = new ArrayList<String>();
      if (inventory.missingHistory()) notes.add("자산 소유 이력 조회 한도를 넘어 일부 과거 귀속을 확인할 수 없습니다.");
      var matches = new ArrayList<Match>();
      if (live.truncated()) notes.add(live.clippedSources().isEmpty() ? "조회 한도를 넘어 현재 구간의 사건 판정을 보류했습니다."
          : "조회가 제한된 수집원의 판정을 보류했습니다.");
      if (!live.truncated() || !live.clippedSources().isEmpty()) matches.addAll(detect(scope, live, inventory, now, notes));
      boolean hasInput = scope.activity() ? live.signalLastSeen().containsKey("AUTH") : !live.signalLastSeen().isEmpty();
      Long liveMatches = live.truncated() || !hasInput ? null : candidates(matches);
      var sources = telemetrySources(scope,inventory,live,now);
      if (sources.stream().anyMatch(s -> "PARTIAL".equals(s.status())) && !live.truncated() && !live.coverageTruncated())
        notes.add("일부 수집원에서 탐지에 필요한 필드를 확인하지 못했습니다.");
      boolean noOtherGap = notes.isEmpty();
      boolean delayed = health(scope, live, inventory.sources(), now, notes) && noOtherGap;
      boolean liveComplete = notes.isEmpty();
      int liveNotes = notes.size();
      notes.addAll(extra);
      PriorityHuntTelemetry.LateWindow late = null;
      boolean receiptsRead = true;
      if (scope.activity()) {
        // ClickHouse stores milliseconds. Include receipts committed in the same tick as the last scan.
        Instant since = prior.liveUntil() == null ? now : later(prior.liveUntil().minusMillis(1), now.minus(HISTORY));
        try { late = telemetry.lateActivity(since, now, liveFrom); }
        catch (RuntimeException failure) {
          notes.add("늦게 도착한 계정 기록의 수신 범위를 확인하지 못해 같은 구간을 재시도합니다.");
          receiptsRead = false;
        }
      }
      var history = new ArrayList<Coverage>();
      var replay = replay(scope, liveFrom, live.truncated(), late, now, inventory, matches, notes, history);
      boolean background = replay.before() != null || replay.pending() != null;
      if (!scope.activity() && background) notes.add("과거 기록을 소급 분석하고 있습니다.");
      if (!scope.activity() && replay.incomplete()) notes.add("자료가 부족하거나 조회 한도를 넘은 과거 구간이 있습니다.");
      List<Match> resolved = matches.isEmpty() ? List.of() : attribution.resolve(matches);
      if (!resolved.isEmpty()) {
        try { resolved = alerts.enrich(resolved); }
        catch (RuntimeException e) { notes.add("연관 운영 경보를 읽지 못했습니다."); }
      }
      String status = notes.isEmpty() ? "READY" : delayed && notes.size() == liveNotes ? "DELAYED" : "PARTIAL";
      String label = scope.activity() ? "계정 행위" : "위협 지표";
      String message = label + " · " + (notes.isEmpty() ? "확인 가능한 수집 범위의 분석을 마쳤습니다." : String.join(" ", notes));
      if (scope.activity() && background) message += " 과거 기록 재분석 진행 중.";
      if (scope.activity() && replay.incomplete()) message += " 과거 일부 구간의 입력이 부족합니다.";
      var next = new Window(prior.id(), now, receiptsRead ? now : prior.liveUntil(), replay.before(), replay.floor(), replay.finished(),
          replay.seconds(), replay.incomplete(), liveComplete, replay.pending(), replay.fullScheduledAt());
      Instant observed = scope.activity() ? live.lastAgentAt() : latest(live.lastAgentAt(), live.lastRouterAt());
      var cover = new Coverage(scope.detector(),status,message,observed,liveFrom,now,live.examined(),liveMatches,sources);
      return new Result(next,scope.measured(cover),resolved,history);
    } catch (RuntimeException e) {
      LoggerFactory.getLogger(getClass()).warn("Priority hunt {} failed ({})", scope.detector(), e.getClass().getSimpleName());
      var unchanged = new Window(prior.id(),now,prior.liveUntil(),prior.before(),prior.floor(),
          prior.finished(),prior.seconds(),prior.incomplete(),false,prior.pending(),prior.fullScheduledAt());
      String label = scope.activity() ? "계정 행위" : "위협 지표";
      return new Result(unchanged, new Coverage(scope.detector(), "FAILED", label + " 자료 조회에 실패했습니다. 다음 주기에 재시도합니다.", null), List.of());
    }
  }

  private Telemetry read(Scope scope, Instant from, Instant until, Instant asOf) {
    return scope.activity() ? telemetry.readActivity(from, until, asOf)
        : telemetry.readIndicators(from, until, asOf, scope.indicators());
  }

  private static List<SourceCoverage> telemetrySources(Scope scope,Inventory inventory,Telemetry data,Instant until) {
    var sources = sourceCoverage(inventory.sources(),data.sourceLastSeen(),data.sourceSignals(),requiredSignals(scope),
        until,scope.activity() ? Set.of("AGENT") : Set.of("AGENT","SECURITY_ROUTER"),
        data.truncated() && data.clippedSources().isEmpty());
    if (data.clippedSources().isEmpty()) return sources;
    return sources.stream().map(s -> data.clippedSources().contains(s.source())
        ? new SourceCoverage(s.source(),s.assetUid(),"PARTIAL",s.lastObservationAt(),"조회가 제한되어 이 수집원의 판정을 보류했습니다.")
        : s).toList();
  }

  private List<Match> detect(Scope scope, Telemetry data, Inventory inventory, Instant now, List<String> notes) {
    if (scope.activity()) return PriorityHuntAccountDetector.correlate(data.rows(), inventory.assets(), inventory.bindings(), now);
    var matches = new ArrayList<Match>();
    var ips = scope.indicators().stream().filter(i -> "ip".equals(i.type())).toList();
    if (!ips.isEmpty()) matches.addAll(PriorityHuntCorrelator.correlate(data.rows(), ips, inventory.assets(), inventory.bindings(), now));
    matches.addAll(PriorityHuntIndicatorDetector.correlate(data.rows(), scope.indicators(), inventory.assets(), inventory.bindings(), now));
    if (matches.isEmpty()) return List.of();
    try {
      var enriched = notices.enrich(matches, data.rows(), now);
      if (enriched.stream().anyMatch(m -> m.gaps().contains(PriorityHuntRouterNotices.LIMITED)))
        notes.add(PriorityHuntRouterNotices.LIMITED);
      return enriched;
    }
    catch (RuntimeException e) {
      notes.add("원본 연결에서 파생된 Router 알림을 확인하지 못했습니다.");
      return matches;
    }
  }

  private Replay replay(Scope scope, Instant liveFrom, boolean clipped, PriorityHuntTelemetry.LateWindow late,
                        Instant now, Inventory inventory,
                        List<Match> matches, List<String> notes, List<Coverage> history) {
    Window w = scope.window();
    Instant before = w.before(), floor = w.floor(), finished = w.finished();
    boolean incomplete = w.incomplete();
    int step = w.seconds();
    Instant retentionFloor = now.minus(HISTORY);
    Span pending = w.pending();
    Span active = Span.of(floor, before);
    Instant fullScheduledAt = w.fullScheduledAt();
    // The full IOC sweep has its own watermark. Finishing a short retry cannot postpone it.
    if (fullScheduledAt == null || !scope.activity() && !fullScheduledAt.isAfter(now.minus(Duration.ofDays(1)))) {
      Instant firstValidity = scope.activity() ? now.minus(Duration.ofDays(1)) : scope.indicators().stream().map(Indicator::validFrom)
          .map(t -> t == null ? retentionFloor : t).min(Instant::compareTo).orElse(retentionFloor);
      Span baseline = Span.of(later(retentionFloor, firstValidity), liveFrom.plus(WINDOW));
      if (active == null) {
        active = baseline;
        incomplete = false;
        step = NORMAL_STEP;
      } else if (!active.contains(baseline)) pending = Span.union(pending, baseline);
      fullScheduledAt = now;
    }
    Span incoming = clipped ? Span.of(liveFrom, now) : null;
    if (late != null) {
      Instant end = late.last().plus(WINDOW).plusMillis(1);
      incoming = Span.union(incoming, Span.of(late.first().minus(WINDOW), end.isAfter(now) ? now : end));
      // A late event can add proof to an episode in an already-checked part of the initial sweep.
      if (scope.activity() && !clipped && active != null && incoming != null && !active.contains(incoming)) {
        pending = Span.union(pending,active);
        active = incoming;
        step = NORMAL_STEP;
      }
    }
    if (w.liveUntil() != null && w.liveUntil().isBefore(liveFrom)) {
      // A long outage gets immediate attention. Save the old cursor before replacing it.
      pending = Span.union(pending, active);
      active = Span.of(later(w.liveUntil().minus(WINDOW), retentionFloor), liveFrom.plus(WINDOW));
      step = NORMAL_STEP;
    }
    if (active == null || !active.contains(incoming)) pending = Span.union(pending, incoming);
    if (active == null && pending != null) {
      active = pending;
      pending = null;
      step = NORMAL_STEP;
    } else if (active == null && scope.activity() && floor != null && floor.isBefore(retentionFloor)) {
      incomplete = false;
      floor = null;
    }
    // Rotate over retained six-hour UTC slices. This also catches delayed canonical writes and installations
    // without a raw receipt table. The persisted slot advances only after a successful probe or an expired slice.
    if (scope.activity() && pending == null && w.fullScheduledAt() != null) {
      long seconds = LEGACY_SLOT_INTERVAL.toSeconds();
      long current = Math.floorDiv(now.getEpochSecond(),seconds);
      long due = Math.max(Math.floorDiv(w.fullScheduledAt().getEpochSecond(),seconds) + 1,current - LEGACY_SLOTS + 1);
      if (due <= current) {
        long newestBucket = Math.floorDiv(liveFrom.minusMillis(1).getEpochSecond(),NORMAL_STEP);
        long bucket = newestBucket - Math.floorMod(newestBucket - due,LEGACY_SLOTS);
        Instant start = Instant.ofEpochSecond(bucket * NORMAL_STEP);
        Instant end = start.plusSeconds(NORMAL_STEP);
        Span slice = Span.of(later(retentionFloor,start),end.isBefore(liveFrom) ? end : liveFrom);
        try {
          var unstamped = slice == null ? null : telemetry.unstampedActivity(slice.from(),slice.until(),now);
          if (unstamped != null) {
            Span review = Span.of(later(retentionFloor,unstamped.first().minus(WINDOW)),unstamped.last().plus(WINDOW).plusMillis(1));
            if (active == null) { active = review; step = NORMAL_STEP; }
            else if (!active.contains(review)) pending = review;
          }
          fullScheduledAt = Instant.ofEpochSecond(due * seconds);
        } catch (RuntimeException unavailable) {
          notes.add("수신 시각이 없는 과거 계정 기록의 재검사 구간을 다음 주기에 재시도합니다.");
        }
      }
    }
    if (active == null) return new Replay(null, floor, finished, step, incomplete, pending, fullScheduledAt);
    before = active.until();
    floor = later(active.from(), retentionFloor);
    if (!before.isAfter(floor)) return new Replay(null, floor, now, step, incomplete, pending, fullScheduledAt);
    Instant next = later(floor, before.minusSeconds(step));
    Instant from = later(floor, next.minus(WINDOW));
    Telemetry past;
    try { past = read(scope, from, before, now); }
    catch (RuntimeException e) {
      notes.add("과거 자료를 읽지 못해 같은 구간을 재시도합니다.");
      return new Replay(before,floor,finished,step,incomplete,pending,fullScheduledAt);
    }
    var sources = telemetrySources(scope,inventory,past,before);
    var filtered = !past.truncated() || !past.clippedSources().isEmpty() ? detect(scope,past,inventory,now,notes) : List.<Match>of();
    matches.addAll(filtered);
    boolean limited = past.truncated() || past.coverageTruncated() || sources.stream().anyMatch(s -> !"READY".equals(s.status()));
    history.add(scope.measured(new Coverage(scope.detector(),limited ? "PARTIAL" : "READY","과거 기록 재분석",
        scope.activity() ? past.lastAgentAt() : latest(past.lastAgentAt(),past.lastRouterAt()),from,before,
        past.examined(),past.truncated() ? null : candidates(filtered),sources)));
    if (past.truncated() && step > MIN_STEP)
      return new Replay(before,floor,finished,Math.max(MIN_STEP, step / 2),incomplete,pending,fullScheduledAt);
    incomplete |= past.truncated() || past.coverageTruncated() || missingSince(past.lastAgentAt(), next)
        || !scope.activity() && missingSince(past.lastRouterAt(), next)
        || requiredSignals(scope).keySet().stream().anyMatch(signal -> missingSince(past.signalLastSeen().get(signal), next))
        || inventory.sources().missing(past, next, before, scope.activity()) > 0;
    return new Replay(next.equals(floor) ? null : next, floor, next.equals(floor) ? now : finished,
        past.truncated() ? step : NORMAL_STEP, incomplete, pending, fullScheduledAt);
  }

  private static Map<String,String> requiredSignals(Scope scope) {
    var signals = new LinkedHashMap<String,String>();
    if (scope.activity()) {
      signals.put("AUTH","인증 기록");
      signals.put("AUTH_SESSION","성공 로그인 세션");
      signals.put("PROCESS_NETWORK","프로세스 연결");
    } else {
      for (var indicator : scope.indicators()) {
        switch (indicator.type()) {
          case "ip" -> signals.put("ROUTER_FLOW","Router 플로우");
          case "domain" -> signals.put("DOMAIN","도메인 관측");
          case "sha256" -> signals.put("SHA256","파일 해시 관측");
          default -> throw new IllegalArgumentException("알 수 없는 지표 유형");
        }
      }
    }
    return signals;
  }

  private boolean health(Scope scope, Telemetry live, Sources sources, Instant now, List<String> notes) {
    Instant cutoff = now.minus(FRESHNESS);
    boolean delayed = false;
    boolean missing = false;
    if (live.coverageTruncated()) notes.add("수집원 목록이 조회 한도를 넘어 일부 수집 상태만 확인했습니다.");
    Map<String,Instant> observed = new LinkedHashMap<>();
    observed.put("Agent",live.lastAgentAt());
    if (!scope.activity()) observed.put("Router",live.lastRouterAt());
    requiredSignals(scope).forEach((key, label) -> observed.put(label, live.signalLastSeen().get(key)));
    for (var input : observed.entrySet()) {
      if (!missingSince(input.getValue(), cutoff)) continue;
      if (input.getValue() == null) {
        notes.add("최근 " + input.getKey() + " 수집을 확인할 수 없습니다.");
        missing = true;
      } else {
        notes.add(input.getKey() + " 수집이 15분 이상 지연되었습니다.");
        delayed = true;
      }
    }
    int absent = sources.missing(live, Instant.MIN, now, scope.activity());
    int behind = sources.missing(live, cutoff, now, scope.activity()) - absent;
    if (absent > 0) notes.add("등록 수집원 " + absent + "곳의 관측을 현재 조회 구간에서 확인할 수 없습니다.");
    if (behind > 0) {
      delayed = true;
      notes.add("등록 수집원 " + behind + "곳의 마지막 관측이 15분 이상 지연되었습니다.");
    }
    return delayed && !missing && absent == 0 && !live.truncated() && !live.coverageTruncated();
  }

  private static String overall(List<Coverage> lanes) {
    if (lanes.stream().allMatch(c -> c.status().equals("READY"))) return "READY";
    if (lanes.stream().allMatch(c -> Set.of("FAILED","NEEDS_CONFIGURATION").contains(c.status()))) return "FAILED";
    if (lanes.stream().allMatch(c -> Set.of("READY","DELAYED").contains(c.status()))) return "DELAYED";
    return "PARTIAL";
  }

  private List<Scope> scopes(List<Indicator> all, Map<String,Window> windows) {
    var byValue = new TreeMap<String,List<Indicator>>();
    all.forEach(i -> byValue.computeIfAbsent(i.type() + "/" + i.value(), unused -> new ArrayList<>()).add(i));
    var groups = new ArrayList<>(byValue.values());
    var scopes = new ArrayList<Scope>();
    for (int start = 0; start < groups.size(); start += INDICATOR_BATCH) {
      var indicators = groups.subList(start, Math.min(start + INDICATOR_BATCH, groups.size())).stream()
          .flatMap(items -> items.stream().sorted(Comparator.comparing(Indicator::id))).toList();
      String id;
      try { id = HuntWorkspace.hash(json.writeValueAsString(indicators)); }
      catch (JsonProcessingException e) { throw new IllegalStateException("Invalid IOC revision",e); }
      scopes.add(new Scope(windows.getOrDefault(id,Window.fresh(id)), indicators));
    }
    return scopes;
  }

  private static Instant latest(Instant a, Instant b) {
    if (a == null) return b;
    return b == null || a.isAfter(b) ? a : b;
  }
  private static Instant later(Instant a, Instant b) { return a.isAfter(b) ? a : b; }
  private static boolean missingSince(Instant observation, Instant from) {
    return observation == null || observation.isBefore(from);
  }
}
