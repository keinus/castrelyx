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
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import static org.castrelyx.manager.hunt.v2.PriorityHunt.*;
import static org.castrelyx.manager.hunt.v2.PriorityHuntRanges.*;

@Component
public class PriorityHuntScheduler {
  private static final Duration WINDOW = Duration.ofMinutes(30);
  private static final Duration FRESHNESS = Duration.ofMinutes(15);
  private static final Duration LIVE_LOOKBACK = Duration.ofMinutes(35);
  // A warning can follow its wire by 30 minutes; retain the full periodic window on either side.
  private static final Duration NOVEL_OVERLAP = WINDOW.multipliedBy(2);
  private static final Duration NOVEL_LOOKBACK = LIVE_LOOKBACK.plus(WINDOW);
  private static final Duration MAX_CATCHUP = Duration.ofHours(2);
  static final String ACCOUNT_SCOPE = HuntWorkspace.hash("priority-account-sequence-v1");
  static final String NOVEL_SCOPE = HuntWorkspace.hash("priority-new-destination-periodic-v1");
  private static final int INDICATOR_BATCH = 100;
  private final PriorityHuntIntel intel;
  private final PriorityHuntTelemetry telemetry;
  private final PriorityHuntNovelTelemetry novelTelemetry;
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
      PriorityHuntStore store, PriorityHuntAlertContext alerts, PriorityHuntRanges ranges,
      PriorityHuntAttribution attribution, PriorityHuntRouterNotices notices,
      AssetService assets, ObjectMapper json, Clock clock,
      @Value("${manager.hunt.priority-enabled:true}") boolean enabled) {
    this.intel = intel;
    this.telemetry = telemetry;
    this.novelTelemetry = novelTelemetry;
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

  private record Scope(Window window, List<Indicator> indicators) {
    boolean activity() { return ACCOUNT_SCOPE.equals(window.id()); }
    String detector() { return activity() ? "ACCOUNT_SEQUENCE" : "IOC_OBSERVATION"; }
  }
  private record Result(Window next, Coverage coverage, List<Match> matches) {}
  private record Inventory(List<Asset> assets, Sources sources, List<Binding> bindings, boolean missingHistory) {}
  private record Replay(Instant before, Instant floor, Instant finished, int seconds, boolean incomplete,
                        Span pending, Instant fullScheduledAt) {}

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
        return new Inventory(assets.listAssets(), sources, bindings, history.truncated());
      });
      var activity = new Scope(windows.getOrDefault(ACCOUNT_SCOPE, Window.fresh(ACCOUNT_SCOPE)), List.of());
      Intel loaded = loadIntel(now);
      var results = List.of(evaluate(activity, inventory, now, List.of()),
          indicators(windows, inventory, now, loaded),
          novel(windows.getOrDefault(NOVEL_SCOPE, Window.fresh(NOVEL_SCOPE)), loaded, now));
      var lanes = results.stream().map(Result::coverage).toList();
      String status = overall(lanes);
      var matches = results.stream().flatMap(r -> r.matches().stream()).toList();
      String message = String.join(" ", lanes.stream().map(Coverage::message).toList());
      var scan = new Scan(status, message, matches, lanes);
      ranges.finish(token, () -> {
        store.publish(now, scan);
        for (Result r : results) if (r.next() != null) ranges.save(r.next());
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

  private Result novel(Window prior, Intel intel, Instant now) {
    String kind = PriorityHuntNovelDetector.KIND;
    Instant cursor = prior.liveUntil();
    // A full 7-day baseline must fit inside the 30-day retention horizon.
    Instant floor = now.minus(HISTORY).plus(Duration.ofDays(7)).plus(NOVEL_OVERLAP);
    if (cursor != null && cursor.isBefore(floor)) cursor = floor;
    boolean catchingUp = cursor != null && cursor.isBefore(now.minus(WINDOW));
    Instant liveFrom = now.minus(NOVEL_LOOKBACK);
    if (!catchingUp && cursor != null && cursor.minus(NOVEL_OVERLAP).isBefore(liveFrom)) liveFrom = cursor.minus(NOVEL_OVERLAP);
    try {
      var live = novelTelemetry.read(liveFrom, now, now);
      var notes = new LinkedHashSet<String>();
      var matches = new ArrayList<Match>();
      collectNovel(live, intel, now, matches, notes);
      Instant next = now;
      if (catchingUp) {
        next = cursor.plus(WINDOW);
        try {
          collectNovel(novelTelemetry.read(cursor.minus(NOVEL_OVERLAP), next, now), intel, now, matches, notes);
          if (!next.isBefore(liveFrom.plus(NOVEL_OVERLAP))) next = now;
          else notes.add("중단 중 수집된 Router 기록을 소급 분석하고 있습니다.");
        } catch (RuntimeException failure) {
          next = cursor;
          notes.add("이전 Router 기록을 읽지 못해 다음 주기에 재시도합니다.");
        }
      }
      if (intel.partial()) notes.add("일부 위협 지표와의 중복 여부를 확인할 수 없습니다.");
      String status = "READY";
      if (live.lastRouterAt() == null) notes.add("최근 Router 연결 수집을 확인할 수 없습니다.");
      else if (live.lastRouterAt().isBefore(now.minus(FRESHNESS))) {
        if (notes.isEmpty()) status = "DELAYED";
        notes.add("Router의 마지막 연결 관측이 15분 이상 지연되었습니다.");
      }
      if (status.equals("READY") && !notes.isEmpty()) status = "PARTIAL";
      var coverage = new Coverage(kind, status, notes.isEmpty() ? "신규 목적지의 주기적 통신과 같은 연결의 Router 경고를 대조했습니다."
          : String.join(" ", notes), live.lastRouterAt());
      var saved = new Window(prior.id(),now,next,null,null,null,NORMAL_STEP,false,"READY".equals(status),null,null);
      return new Result(saved, coverage, matches.isEmpty() ? List.of() : attribution.resolve(matches));
    } catch (RuntimeException e) {
      LoggerFactory.getLogger(getClass()).warn("New destination hunt failed ({})", e.getClass().getSimpleName());
      return new Result(null, new Coverage(kind, "FAILED", "신규 목적지의 Router 기록 조회에 실패했습니다. 다음 주기에 재시도합니다.", null), List.of());
    }
  }

  private static void collectNovel(PriorityHuntNovelTelemetry.Snapshot data, Intel intel, Instant asOf,
      List<Match> matches, Set<String> notes) {
    if (data.limited()) notes.add("조회 한도 내에서 연결 전체를 확인한 대상만 분석했습니다.");
    if (data.historyMissing()) notes.add("일부 출발지의 이전 7일 기록이 3개 날짜에 미치지 않아 판정을 보류했습니다.");
    matches.addAll(PriorityHuntNovelDetector.correlate(data.flows(), intel.indicators(), asOf));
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
      if (live.truncated()) notes.add("조회 한도를 넘어 현재 구간의 사건 판정을 보류했습니다.");
      else matches.addAll(detect(scope, live, inventory, now, notes));
      boolean noOtherGap = notes.isEmpty();
      boolean delayed = health(scope, live, inventory.sources(), now, notes) && noOtherGap;
      boolean liveComplete = notes.isEmpty();
      int liveNotes = notes.size();
      notes.addAll(extra);
      PriorityHuntTelemetry.LateWindow late = null;
      boolean receiptsRead = true;
      if (scope.activity()) {
        // ClickHouse stores milliseconds. Include receipts committed in the same tick as the last scan.
        Instant since = prior.liveUntil() == null ? now.minus(HISTORY) : later(prior.liveUntil().minusMillis(1), now.minus(HISTORY));
        try { late = telemetry.lateActivity(since, now, liveFrom); }
        catch (RuntimeException failure) {
          notes.add("늦게 도착한 계정 기록의 수신 범위를 확인하지 못해 같은 구간을 재시도합니다.");
          receiptsRead = false;
        }
      }
      var replay = replay(scope, liveFrom, live.truncated(), late, now, inventory, matches, notes);
      if (replay.before() != null || replay.pending() != null) notes.add("과거 기록을 소급 분석하고 있습니다.");
      if (replay.incomplete()) notes.add("자료가 부족하거나 조회 한도를 넘은 과거 구간이 있습니다.");
      List<Match> resolved = matches.isEmpty() ? List.of() : attribution.resolve(matches);
      if (!resolved.isEmpty()) {
        try { resolved = alerts.enrich(resolved); }
        catch (RuntimeException e) { notes.add("연관 운영 경보를 읽지 못했습니다."); }
      }
      String status = notes.isEmpty() ? "READY" : delayed && notes.size() == liveNotes ? "DELAYED" : "PARTIAL";
      String label = scope.activity() ? "계정 행위" : "위협 지표";
      String message = label + " · " + (notes.isEmpty() ? "확인 가능한 수집 범위의 분석을 마쳤습니다." : String.join(" ", notes));
      var next = new Window(prior.id(), now, receiptsRead ? now : prior.liveUntil(), replay.before(), replay.floor(), replay.finished(),
          replay.seconds(), replay.incomplete(), liveComplete, replay.pending(), replay.fullScheduledAt());
      Instant observed = scope.activity() ? live.lastAgentAt() : latest(live.lastAgentAt(), live.lastRouterAt());
      return new Result(next, new Coverage(scope.detector(),status,message,observed), resolved);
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
                        List<Match> matches, List<String> notes) {
    Window w = scope.window();
    Instant before = w.before(), floor = w.floor(), finished = w.finished();
    boolean incomplete = w.incomplete();
    int step = w.seconds();
    Instant retentionFloor = now.minus(HISTORY);
    Span pending = w.pending();
    Span active = Span.of(floor, before);
    Instant fullScheduledAt = w.fullScheduledAt();
    // The full IOC sweep has its own watermark. Finishing a short retry cannot postpone it.
    if (!scope.activity() && (fullScheduledAt == null || !fullScheduledAt.isAfter(now.minus(Duration.ofDays(1))))) {
      Instant firstValidity = scope.indicators().stream().map(Indicator::validFrom)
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
    if (past.truncated() && step > MIN_STEP)
      return new Replay(before,floor,finished,Math.max(MIN_STEP, step / 2),incomplete,pending,fullScheduledAt);
    incomplete |= past.truncated() || past.coverageTruncated() || missingSince(past.lastAgentAt(), next)
        || !scope.activity() && missingSince(past.lastRouterAt(), next)
        || requiredSignals(scope).keySet().stream().anyMatch(signal -> missingSince(past.signalLastSeen().get(signal), next))
        || inventory.sources().missing(past, next, before, scope.activity()) > 0;
    if (!past.truncated()) matches.addAll(detect(scope,past,inventory,now,notes));
    return new Replay(next.equals(floor) ? null : next, floor, next.equals(floor) ? now : finished,
        past.truncated() ? step : NORMAL_STEP, incomplete, pending, fullScheduledAt);
  }

  private static Map<String,String> requiredSignals(Scope scope) {
    var signals = new LinkedHashMap<String,String>();
    if (scope.activity()) {
      signals.put("AUTH","인증 기록");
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
