package org.castrelyx.manager.hunt.v2;

import static org.castrelyx.manager.hunt.v2.PriorityHunt.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Automatic decisions share the case publication transaction and never require a user or a private investigation. */
@Service
public class HuntFollowUps {
  private static final Duration WINDOW = Duration.ofMinutes(30);
  private static final int DUE_BATCH = 256;
  private static final int HISTORY_PER_CASE = 12;
  private static final String NOVEL = "NEW_DESTINATION_PERIODIC";
  private final JdbcTemplate db;
  private final ObjectMapper json;

  HuntFollowUps(JdbcTemplate db, ObjectMapper json) {
    this.db = db;
    this.json = json;
  }

  public record EvidenceRef(String id, String source, String kind, Instant at, String relation, String originId) {
    static EvidenceRef of(Evidence item) {
      return new EvidenceRef(item.id(), item.source(), item.kind(), item.at(), item.relation(), item.originId());
    }
  }
  public record Decision(long version, String status, String actor, Instant checkedAt, Instant windowFrom,
      Instant windowEnd, String detector, String source, String assetUid, String priority, String coverageStatus,
      Instant coverageFrom, Instant coverageUntil, String message, List<EvidenceRef> evidence, List<String> gaps) {}
  private record Scope(String detector, String source, String asset, String indicatorKey, String priority, boolean disputed,
      Instant from, Instant end) {}
  private record State(String id, Scope scope, String key, String directKey, String reason,
      Instant decisionAt, Instant coveredUntil) {}
  private record Check(String status, String message, Instant from, Instant until) {
    static Check missing(String status, String message) { return new Check(status, message, null, null); }
  }
  private record Outcome(String status, String reason, String message, boolean track) {}
  private record Span(Instant from, Instant until) {}
  private record Review(Check check, Instant coveredUntil, boolean newCoverage) {}

  void record(String caseId, Match match, Instant checkedAt, Coverage lane) {
    record(caseId, match, checkedAt, lane == null ? List.of() : List.of(lane));
  }

  void record(String caseId, Match match, Instant checkedAt, List<Coverage> lanes) {
    Instant observed = checkedAt.truncatedTo(ChronoUnit.MILLIS);
    State before = db.query("select * from hunt_priority_followups where case_id=?", (rs, n) -> state(rs), caseId)
        .stream().findFirst().orElse(null);
    Scope scope = scope(match);
    String key = evidenceKey(match);
    boolean sameScope = before != null && before.scope().equals(scope);
    if (before != null && !sameScope) db.update("delete from hunt_priority_followup_windows where case_id=?", caseId);
    var review = inspect(caseId, scope, sameScope ? before.coveredUntil() : null, lanes, observed);
    Instant covered = review.coveredUntil();
    if (before != null && key.equals(before.key())) {
      if (review.newCoverage()) {
        if (observed.isBefore(scope.end()) && "TRACKING".equals(before.reason())) trackingProgress(before, review, observed);
        db.update("""
          update hunt_priority_followups set covered_until=?, next_check_at=case
            when follow_status in ('TRACKING','INSUFFICIENT_DATA') and window_end<=? then ? else next_check_at end
          where case_id=?
          """, ts(covered), ts(observed), ts(observed), caseId);
      }
      return;
    }

    String directKey = digest(match.evidence().stream().filter(e -> "DIRECT".equals(e.relation()))
        .map(EvidenceRef::of).map(this::encode).sorted().toList());
    Outcome outcome = assess(match, before, directKey);
    Instant at = before == null || observed.isAfter(before.decisionAt()) ? observed : before.decisionAt();
    Instant next = outcome.track() ? scope.end() : null;
    if (next != null && before != null && !next.isAfter(at)) next = at.plusMillis(1);
    boolean revisit = NOVEL.equals(scope.detector()) && Set.of("P2", "P3").contains(scope.priority())
        && !"EXPLAINED".equals(outcome.status()) && match.evidence().stream().anyMatch(e -> "history.baseline".equals(e.kind()));
    db.update("""
        insert into hunt_priority_followups(case_id,detector,source_id,asset_uid,indicator_key,priority,disputed,evidence_key,
          direct_key,evidence_at,window_from,window_end,covered_until,follow_status,decision_reason,decision_at,
          next_check_at,prior_visit_eligible) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        on duplicate key update detector=values(detector),source_id=values(source_id),asset_uid=values(asset_uid),
          indicator_key=values(indicator_key),priority=values(priority),disputed=values(disputed),evidence_key=values(evidence_key),direct_key=values(direct_key),
          evidence_at=values(evidence_at),window_from=values(window_from),window_end=values(window_end),
          covered_until=values(covered_until),follow_status=values(follow_status),decision_reason=values(decision_reason),
          decision_at=values(decision_at),next_check_at=values(next_check_at),prior_visit_eligible=values(prior_visit_eligible)
        """, caseId, scope.detector(), scope.source(), scope.asset(), scope.indicatorKey(), scope.priority(), scope.disputed(), key,
        directKey, ts(at), ts(scope.from()), ts(scope.end()), ts(covered), outcome.status(), outcome.reason(), ts(at), ts(next), revisit);
    append(caseId, scope, outcome, review.check(), at, match.evidence().stream().map(EvidenceRef::of).toList(), match.gaps());
  }

  private static Outcome assess(Match match, State before, String directKey) {
    if (NOVEL.equals(match.detectionKind()) && "P3".equals(match.priority()) && match.evidence().stream()
        .anyMatch(e -> "activity.explained".equals(e.kind()) && "COUNTEREVIDENCE".equals(e.relation())
            && Objects.equals(match.observer(), e.source()) && e.at() != null && e.at().isBefore(match.firstSeenAt())))
      return new Outcome("EXPLAINED", "PRIOR_VISIT", "같은 센서와 출발지에서 목적지의 이전 방문을 확인해 신규 목적지 판정을 정정했습니다.", false);
    if ("AMBIGUOUS".equals(match.attribution()))
      return new Outcome("INSUFFICIENT_DATA", "ATTRIBUTION", "관측 당시의 자산 귀속이 충돌해 관련 근거를 재검토합니다.", false);
    if ("P1".equals(match.priority()))
      return new Outcome("CORROBORATED", "P1", "자산과 직접 연결된 후속 근거를 확인해 P1으로 판정했습니다.", false);
    if ("P2".equals(match.priority()) && before != null
        && (!"P2".equals(before.scope().priority()) || !directKey.equals(before.directKey())))
      return new Outcome("CORROBORATED", "P2_EVIDENCE", "같은 사례에서 추가 직접 근거를 확인해 P2 판정에 반영했습니다.", false);
    String message = before != null ? "새 관측을 반영해 같은 사례의 후속 기록을 다시 확인합니다."
        : "P2".equals(match.priority()) ? "P2 조사 후보의 근거를 확보해 후속 기록을 확인하고 있습니다."
        : "관측된 행동과 연결되는 후속 기록을 확인하고 있습니다.";
    return new Outcome("TRACKING", "TRACKING", message, true);
  }

  private static Scope scope(Match match) {
    String detector = "IP_PERIODIC".equals(match.detectionKind()) ? "IOC_OBSERVATION" : match.detectionKind();
    var threshold = match.evidence().stream().filter(e -> "firewall.threshold".equals(e.kind()))
        .map(Evidence::at).filter(Objects::nonNull).max(Instant::compareTo);
    Instant anchor = switch (detector) {
      case "ACCOUNT_SEQUENCE" -> match.firstSeenAt();
      case "FIREWALL_ACCESS" -> threshold.orElse(match.lastSeenAt());
      default -> match.lastSeenAt();
    };
    anchor = anchor.truncatedTo(ChronoUnit.MILLIS);
    String raw = Objects.toString(match.observer(), "");
    String type = switch (match.detectionKind()) {
      case "ACCOUNT_SEQUENCE" -> "AGENT:";
      case "FIREWALL_ACCESS" -> "SYSLOG:";
      case NOVEL, "IP_PERIODIC" -> "SECURITY_ROUTER:";
      default -> match.evidence().stream().filter(e -> "DIRECT".equals(e.relation()) && raw.equals(e.source()))
          .map(e -> e.kind().startsWith("zeek.") || e.kind().startsWith("suricata.") ? "SECURITY_ROUTER:" : "AGENT:")
          .findFirst().orElse("");
    };
    String source = raw.isEmpty() || raw.startsWith(type) ? raw : type + raw;
    boolean uncertain = "AMBIGUOUS".equals(match.attribution()) || "FIREWALL_ACCESS".equals(detector) && threshold.isEmpty();
    String indicatorKey = "IOC_OBSERVATION".equals(detector) && match.subject() != null && !match.subject().isBlank()
        ? HuntWorkspace.hash(match.subjectType() + "\0" + match.subject()) : null;
    return new Scope(detector, source, match.assetUid(), indicatorKey, match.priority(), uncertain,
        anchor, anchor.plus(WINDOW));
  }

  private String evidenceKey(Match match) {
    var revisions = match.evidence().stream().map(item -> encode(List.of(EvidenceRef.of(item),
        item.kind().startsWith("indicator.") ? Objects.toString(item.summary(), "") : ""))).sorted().toList();
    return digest(List.of(match.groupKey(), match.detectionKind(), match.priority(), match.attribution(),
        Objects.toString(match.assetUid(), ""), Objects.toString(match.observer(), ""),
        Objects.toString(match.subjectType(), ""), Objects.toString(match.subject(), ""), match.candidateAssets().stream().sorted().toList(),
        match.firstSeenAt(), match.lastSeenAt(), match.flowCount(), revisions));
  }

  private String digest(Object value) { return HuntWorkspace.hash(encode(value)); }

  private static Check check(Scope scope, Coverage lane, Instant now) {
    if (scope.disputed()) return Check.missing("SCOPE_UNVERIFIED", "관측 당시 자산 또는 추적 시작 조건을 확인할 자료가 부족합니다.");
    if (lane == null || !scope.detector().equals(lane.detector()))
      return Check.missing("NOT_CHECKED", "이번 실행에서 해당 탐지 입력을 조회하지 못했습니다.");
    if ("IOC_OBSERVATION".equals(scope.detector()) && (scope.indicatorKey() == null || !lane.indicatorKeys().contains(scope.indicatorKey())))
      return Check.missing("INDICATOR_NOT_CHECKED", "이 구간에서 해당 위협 지표를 대조한 기록이 없습니다.");
    if (lane.from() == null || lane.until() == null || !lane.from().isBefore(lane.until()))
      return Check.missing("READY".equals(lane.status()) ? "MISSING_WINDOW" : lane.status(), "해당 수집원의 검사 구간을 확인할 수 없습니다.");
    var sources = lane.sources();
    var matching = sources.stream().filter(s -> scope.source().equals(s.source())).distinct().toList();
    if (matching.size() > 1)
      return Check.missing("SOURCE_AMBIGUOUS", "같은 수집원의 자산 또는 상태가 일치하지 않습니다.");
    var source = matching.isEmpty() ? null : matching.getFirst();
    if (source == null || scope.source().isEmpty())
      return Check.missing("MISSING_SOURCE", "관측한 수집원의 후속 조회 범위가 확인되지 않았습니다.");
    Instant until = (lane.until().isAfter(now) ? now : lane.until()).truncatedTo(ChronoUnit.MILLIS);
    Instant from = lane.from().truncatedTo(ChronoUnit.MILLIS);
    if (!("READY".equals(lane.status()) || "PARTIAL".equals(lane.status())) || !"READY".equals(source.status()))
      return new Check("PARTIAL", "해당 수집원의 필수 자료 또는 조회 범위가 부족합니다. "
          + Objects.toString(source.message(), ""), from, until);
    if ("ACCOUNT_SEQUENCE".equals(scope.detector()) && (scope.asset() == null || !scope.asset().equals(source.assetUid())))
      return Check.missing("ASSET_UNVERIFIED", "해당 수집원에서 관측 당시의 같은 자산을 확인할 수 없습니다.");
    if ("FIREWALL_ACCESS".equals(scope.detector()) && firewallTargets(lane, now).stream()
        .noneMatch(s -> s.assetUid().equals(scope.asset()) && !s.lastObservationAt().isBefore(scope.from())))
      return Check.missing("TARGET_UNVERIFIED", "차단을 기록한 수집원에서 대상 호스트까지의 인증된 후속 자료가 부족합니다.");
    if (source.lastObservationAt() == null || source.lastObservationAt().isBefore(scope.from())
        || source.lastObservationAt().isAfter(now) || lane.examined() == null || lane.examined() < 0 || !lane.from().isBefore(until))
      return Check.missing("MISSING_INPUT", "관측 구간에서 해당 수집원의 검사 근거를 확인할 수 없습니다.");
    return new Check("READY", "관측한 수집원의 입력을 대조했습니다.", from, until);
  }

  private static List<SourceCoverage> firewallTargets(Coverage lane, Instant now) {
    var ready = new HashMap<String,SourceCoverage>();
    for (var source : lane.sources()) if ("READY".equals(source.status()) && source.assetUid() != null
        && source.source() != null && source.lastObservationAt() != null && !source.lastObservationAt().isAfter(now))
      ready.put(source.source(), source);
    var targets = new ArrayList<SourceCoverage>();
    for (var agent : ready.values()) {
      if (!agent.source().startsWith("AGENT:")) continue;
      String id = agent.source().substring("AGENT:".length());
      var auth = ready.get("AGENT_AUTH:" + id);
      var socket = ready.get("AGENT_INBOUND:" + id);
      if (auth == null || socket == null || !agent.assetUid().equals(auth.assetUid()) || !agent.assetUid().equals(socket.assetUid())) continue;
      Instant observed = Collections.min(List.of(agent.lastObservationAt(), auth.lastObservationAt(), socket.lastObservationAt()));
      targets.add(new SourceCoverage(agent.source(), agent.assetUid(), "READY", observed, "인증 및 수신 연결 확인"));
    }
    return targets;
  }

  private Review inspect(String id, Scope scope, Instant previous, List<Coverage> lanes, Instant now) {
    var checks = lanes.stream().filter(lane -> scope.detector().equals(lane.detector()))
        .map(lane -> check(scope, lane, now)).toList();
    var measured = checks.stream().filter(c -> "READY".equals(c.status()) && overlaps(scope, c)).toList();
    var check = measured.isEmpty() ? checks.stream().filter(c -> overlaps(scope, c)).findFirst()
        .orElseGet(() -> checks.stream().findFirst().orElseGet(() -> check(scope, null, now))) : measured.getFirst();
    if (measured.isEmpty() || scope.end().equals(previous)) return new Review(check, previous, false);
    var prior = db.query("select range_from,range_until from hunt_priority_followup_windows where case_id=? order by range_from",
        (rs, n) -> new Span(instant(rs, "range_from"), instant(rs, "range_until")), id);
    var ranges = new ArrayList<>(prior);
    for (Check actual : measured) ranges.add(new Span(actual.from().isBefore(scope.from()) ? scope.from() : actual.from(),
        actual.until().isAfter(scope.end()) ? scope.end() : actual.until()));
    ranges.sort(Comparator.comparing(Span::from));
    var merged = new ArrayList<Span>();
    for (Span range : ranges) {
      if (merged.isEmpty() || merged.getLast().until().isBefore(range.from())) merged.add(range);
      else if (range.until().isAfter(merged.getLast().until())) {
        var last = merged.removeLast();
        merged.add(new Span(last.from(), range.until()));
      }
    }
    boolean changed = !prior.equals(merged);
    if (changed) {
      db.update("delete from hunt_priority_followup_windows where case_id=?", id);
      db.batchUpdate("insert into hunt_priority_followup_windows(case_id,range_from,range_until) values(?,?,?)",
          merged, 64, (statement, span) -> {
            statement.setString(1, id);
            statement.setTimestamp(2, ts(span.from()));
            statement.setTimestamp(3, ts(span.until()));
          });
    }
    Span first = merged.getFirst();
    return new Review(check, scope.from().equals(first.from()) ? first.until() : null, changed);
  }

  private static boolean overlaps(Scope scope, Check check) {
    return check.from() != null && check.until() != null && check.from().isBefore(scope.end()) && check.until().isAfter(scope.from());
  }

  void finish(Instant now, List<Coverage> lanes) {
    var pending = new LinkedHashMap<String,State>();
    db.query("""
        select * from hunt_priority_followups where next_check_at<=?
        order by next_check_at,case_id limit ?
        """, (rs, n) -> state(rs), ts(now), DUE_BATCH).forEach(s -> pending.put(s.id(), s));
    for (var lane : lanes) affected(lane, now, pending);
    for (State state : pending.values()) {
      Scope scope = state.scope();
      var review = inspect(state.id(), scope, state.coveredUntil(), lanes, now);
      Instant covered = review.coveredUntil();
      if (now.isBefore(scope.end())) {
        if (review.newCoverage() && "TRACKING".equals(state.reason())) trackingProgress(state, review, now);
        if (!Objects.equals(state.coveredUntil(), covered))
          db.update("update hunt_priority_followups set covered_until=? where case_id=?", ts(covered), state.id());
        continue;
      }
      Check check = review.check();
      boolean complete = !scope.disputed() && scope.end().equals(covered);
      Outcome outcome;
      if (complete) {
        check = new Check("READY", "후속 관측 구간을 모두 대조했습니다.", scope.from(), scope.end());
        outcome = new Outcome("NO_ADDITIONAL_EVIDENCE", "COVERED", "확인한 수집원과 관측 구간에서 추가 근거를 찾지 못했습니다.", false);
      } else {
        boolean shortRange = "READY".equals(check.status());
        outcome = new Outcome("INSUFFICIENT_DATA", shortRange ? "INCOMPLETE_WINDOW" : check.status(),
            shortRange ? "해당 수집원의 검사 시간이 후속 관측 구간 전체를 포함하지 않습니다." : check.message(), false);
      }
      boolean changed = review.newCoverage() || !state.reason().equals(outcome.reason());
      if (changed) append(state.id(), scope, outcome, check, now, List.of(), List.of());
      db.update("""
          update hunt_priority_followups set covered_until=?,follow_status=?,decision_reason=?,decision_at=?,next_check_at=null
          where case_id=?
          """, ts(covered), outcome.status(), outcome.reason(), ts(changed ? now : state.decisionAt()), state.id());
    }
  }

  private void trackingProgress(State state, Review review, Instant now) {
    Instant at = now.isAfter(state.decisionAt()) ? now : state.decisionAt();
    var progress = new Outcome("TRACKING", "TRACKING", "해당 수집원의 추가 구간을 검사했습니다. 관측 종료 시각까지 추적합니다.", true);
    append(state.id(), state.scope(), progress, review.check(), at, List.of(), List.of());
    db.update("update hunt_priority_followups set decision_at=? where case_id=?", ts(at), state.id());
  }

  /** Closed gaps are revisited only when a measured, matching source range contributes unseen coverage. */
  private void affected(Coverage lane, Instant at, Map<String,State> pending) {
    if (lane.from() == null || lane.until() == null || !lane.from().isBefore(lane.until()) || lane.examined() == null
        || !Set.of("READY", "PARTIAL").contains(lane.status())) return;
    Instant until = lane.until().isBefore(at) ? lane.until() : at;
    boolean account = "ACCOUNT_SEQUENCE".equals(lane.detector()), firewall = "FIREWALL_ACCESS".equals(lane.detector());
    boolean indicator = "IOC_OBSERVATION".equals(lane.detector());
    if (indicator && lane.indicatorKeys().isEmpty()) return;
    var ready = lane.sources().stream().filter(s -> "READY".equals(s.status()) && s.source() != null
        && s.lastObservationAt() != null && !s.lastObservationAt().isAfter(at)).toList();
    var targets = firewall ? firewallTargets(lane, at) : List.<SourceCoverage>of();
    if (firewall && targets.isEmpty()) return;
    for (int offset = 0; offset < ready.size(); offset += 100) {
      var args = new ArrayList<Object>(List.of(lane.detector(), ts(lane.from()), ts(until), ts(lane.from()), ts(until)));
      var conditions = new ArrayList<String>();
      for (var source : ready.subList(offset, Math.min(offset + 100, ready.size()))) {
        if (account && source.assetUid() == null || firewall && !source.source().startsWith("SYSLOG:")) continue;
        conditions.add(account ? "(f.source_id=? and f.window_from<=? and f.asset_uid=?)" : "(f.source_id=? and f.window_from<=?)");
        args.add(source.source());
        args.add(ts(source.lastObservationAt()));
        if (account) args.add(source.assetUid());
      }
      if (conditions.isEmpty()) continue;
      var sql = """
          select f.* from hunt_priority_followups f where f.detector=? and f.disputed=false
          and f.follow_status in ('TRACKING','INSUFFICIENT_DATA') and f.window_end>? and f.window_from<?
          and not exists (select 1 from hunt_priority_followup_windows w where w.case_id=f.case_id
            and w.range_from<=greatest(?,f.window_from) and w.range_until>=least(?,f.window_end))
          and (
          """ + String.join(" or ", conditions) + ")";
      if (firewall) {
        sql += " and (" + String.join(" or ", Collections.nCopies(targets.size(), "(f.asset_uid=? and f.window_from<=?)")) + ")";
        for (var target : targets) { args.add(target.assetUid()); args.add(ts(target.lastObservationAt())); }
      }
      if (indicator) {
        sql += " and f.indicator_key in (" + String.join(",", Collections.nCopies(lane.indicatorKeys().size(), "?")) + ")";
        args.addAll(lane.indicatorKeys());
      }
      db.query(sql + " order by f.window_end,f.case_id limit " + DUE_BATCH, (rs,n) -> state(rs), args.toArray())
          .forEach(s -> pending.putIfAbsent(s.id(), s));
    }
  }

  private void append(String id, Scope scope, Outcome outcome, Check check, Instant at,
      List<EvidenceRef> evidence, List<String> gaps) {
    db.update("""
        insert into hunt_priority_followup_history(case_id,follow_status,checked_at,detector,source_id,asset_uid,
          priority,window_from,window_end,coverage_status,coverage_from,coverage_until,decision_message,evidence_json,gaps_json)
        values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, id, outcome.status(), ts(at), scope.detector(), scope.source(), scope.asset(), scope.priority(),
        ts(scope.from()), ts(scope.end()), check.status(), ts(check.from()), ts(check.until()), outcome.message(),
        encode(evidence), encode(gaps));
  }

  /** Absorbed histories retain their revision IDs; record() then evaluates the final canonical evidence set. */
  void merge(String absorbedId, String canonicalId) {
    db.update("update hunt_priority_followup_history set case_id=? where case_id=?", canonicalId, absorbedId);
    var absorbed = db.query("select decision_at from hunt_priority_followups where case_id=?",
        (rs, n) -> instant(rs, "decision_at"), absorbedId);
    if (absorbed.isEmpty()) return;
    if (db.queryForList("select case_id from hunt_priority_followups where case_id=?", String.class, canonicalId).isEmpty()) {
      db.update("update hunt_priority_followup_windows set case_id=? where case_id=?", canonicalId, absorbedId);
      db.update("update hunt_priority_followups set case_id=?,evidence_key='' where case_id=?", canonicalId, absorbedId);
    } else {
      db.update("delete from hunt_priority_followup_windows where case_id=?", absorbedId);
      db.update("update hunt_priority_followups set evidence_key='',decision_at=greatest(decision_at,?) where case_id=?",
          ts(absorbed.getFirst()), canonicalId);
      db.update("delete from hunt_priority_followups where case_id=?", absorbedId);
    }
  }

  void expire(Instant cutoff) {
    db.update("delete from hunt_priority_followup_history where checked_at<?", ts(cutoff));
  }

  List<Match> priorVisitCandidates(Instant cutoff, int limit) {
    if (limit <= 0) return List.of();
    return db.query("""
        select c.match_json from hunt_priority_followups f join hunt_priority_cases c on c.id=f.case_id
        where f.prior_visit_eligible=true and c.merged_into is null and c.last_seen_at>=?
        order by f.prior_visit_checked_at,f.case_id limit ?
        """, (rs, n) -> readMatch(rs.getString("match_json")), ts(cutoff), Math.min(limit, 100));
  }

  void markPriorVisitsChecked(List<Match> selected, Instant at) {
    for (Match match : selected) db.update("""
        update hunt_priority_followups set prior_visit_checked_at=?
        where prior_visit_eligible=true and evidence_key=? and case_id in
          (select id from hunt_priority_cases where group_key=? and merged_into is null and first_seen_at=? and last_seen_at=?)
        """, ts(at), evidenceKey(match), match.groupKey(), ts(match.firstSeenAt()), ts(match.lastSeenAt()));
  }

  Map<String,List<Decision>> history(List<String> caseIds) {
    if (caseIds.isEmpty()) return Map.of();
    String in = String.join(",", Collections.nCopies(caseIds.size(), "?"));
    var result = new HashMap<String,List<Decision>>();
    db.query("""
        select h.* from (
          select version,case_id,row_number() over (partition by case_id order by checked_at desc,version desc) as position_in_case
          from hunt_priority_followup_history where case_id in (
        """ + in + ")) ranked join hunt_priority_followup_history h on h.version=ranked.version where ranked.position_in_case<="
            + HISTORY_PER_CASE + " order by ranked.case_id,ranked.position_in_case",
        (ResultSet rs) -> {
          while (rs.next()) result.computeIfAbsent(rs.getString("case_id"), id -> new ArrayList<>()).add(
              new Decision(rs.getLong("version"), rs.getString("follow_status"), rs.getString("actor"),
                  instant(rs, "checked_at"), instant(rs, "window_from"), instant(rs, "window_end"),
                  rs.getString("detector"), rs.getString("source_id"), rs.getString("asset_uid"), rs.getString("priority"),
                  rs.getString("coverage_status"), instant(rs, "coverage_from"), instant(rs, "coverage_until"),
                  rs.getString("decision_message"), read(rs.getString("evidence_json"), new TypeReference<>() {}),
                  read(rs.getString("gaps_json"), new TypeReference<>() {})));
          return null;
        }, caseIds.toArray());
    return result;
  }

  private static State state(ResultSet rs) throws SQLException {
    return new State(rs.getString("case_id"), new Scope(rs.getString("detector"), rs.getString("source_id"),
        rs.getString("asset_uid"), rs.getString("indicator_key"), rs.getString("priority"), rs.getBoolean("disputed"),
        instant(rs, "window_from"), instant(rs, "window_end")), rs.getString("evidence_key"),
        rs.getString("direct_key"), rs.getString("decision_reason"), instant(rs, "decision_at"), instant(rs, "covered_until"));
  }

  Match readMatch(String snapshot) {
    try { return json.readValue(snapshot, Match.class); }
    catch (JsonProcessingException failure) { throw new IllegalStateException("자동 헌팅 근거를 읽을 수 없습니다.", failure); }
  }

  private <T> List<T> read(String snapshot, TypeReference<List<T>> type) {
    if (snapshot == null) return List.of();
    try { return json.readValue(snapshot, type); }
    catch (JsonProcessingException failure) { throw new IllegalStateException("자동 추적 이력을 읽을 수 없습니다.", failure); }
  }

  private String encode(Object value) {
    try { return json.writeValueAsString(value); }
    catch (JsonProcessingException failure) { throw new IllegalStateException("자동 추적 이력을 기록할 수 없습니다.", failure); }
  }

  private static Instant instant(ResultSet rs, String key) throws SQLException {
    var value = rs.getTimestamp(key);
    return value == null ? null : value.toInstant();
  }

  private static Timestamp ts(Instant value) { return value == null ? null : Timestamp.from(value); }
}
