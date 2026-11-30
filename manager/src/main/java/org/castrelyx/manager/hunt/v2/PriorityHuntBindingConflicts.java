package org.castrelyx.manager.hunt.v2;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Evidence;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Match;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class PriorityHuntBindingConflicts {
  private static final int INTERVAL_BATCH = 4;
  private static final int CASE_BATCH = 32;
  private static final Duration RETENTION = Duration.ofDays(30);
  // The periodic IOC detector can link an endpoint receipt within five seconds of the wire observation.
  private static final Duration WIRE_TOLERANCE = Duration.ofSeconds(5);
  private static final Set<String> ENDPOINT_IOC = Set.of("process.network", "process.dns", "process.start", "file.hash");
  private static final Set<String> ACCOUNT_EVENTS = Set.of("auth.login.failure", "pam.authentication.failure",
      "auth.login.success", "auth.privilege.assigned", "auth.privilege.sudo", "account.privilege.add", "process.start", "process.network");
  private static final String CONFLICT_EVIDENCE = "asset.binding.conflict";
  private final JdbcTemplate db;
  private final ObjectMapper json;

  public PriorityHuntBindingConflicts(JdbcTemplate db, ObjectMapper json) {
    this.db = db;
    this.json = json;
  }

  public record Interval(String source, Instant from, Instant until) {
    boolean covers(Evidence receipt) {
      return source.equals(receipt.source()) && receipt.at() != null && !receipt.at().isBefore(from)
          && (until == null || receipt.at().isBefore(until));
    }
  }

  public List<Interval> activeDuring(Instant from, Instant until) {
    if (!from.isBefore(until)) return List.of();
    return db.query("""
        select source_id,conflict_from,until_at from hunt_agent_binding_conflicts
        where conflict_from<? and (until_at is null or until_at>?)
        order by case when reviewed_at is null then 0 else 1 end,reviewed_at,source_id,conflict_from
        """, (row, n) -> {
      Timestamp end = row.getTimestamp("until_at");
      return new Interval(row.getString("source_id"), row.getTimestamp("conflict_from").toInstant(),
          end == null ? null : end.toInstant());
    }, Timestamp.from(until), Timestamp.from(from));
  }

  public Match assess(Match match, List<Interval> intervals) {
    if (intervals.isEmpty()) return match;
    var endpoint = match.evidence().stream().filter(e -> endpointProof(match, e)).toList();
    if (endpoint.isEmpty()) return match;
    var implicated = intervals.stream().filter(interval -> endpoint.stream().anyMatch(interval::covers))
        .distinct().sorted(Comparator.comparing(Interval::from).thenComparing(Interval::source)).toList();
    if (implicated.isEmpty()) return match;
    var candidates = new TreeSet<>(match.candidateAssets());
    if (match.assetUid() != null) candidates.add(match.assetUid());
    var disputed = match.withAttribution(null, null, "AMBIGUOUS", List.copyOf(candidates),
        "직접 근거를 보낸 Agent가 관측 시점에 서로 다른 자산 식별을 보고했습니다.",
        PriorityHuntCorrelator.ATTRIBUTION_CONFLICT);
    var evidence = new ArrayList<>(disputed.evidence());
    for (var interval : implicated) {
      String id = HuntWorkspace.hash(CONFLICT_EVIDENCE + "/" + interval.source() + "/" + interval.from());
      if (evidence.stream().anyMatch(e -> CONFLICT_EVIDENCE.equals(e.kind()) && id.equals(e.id()))) continue;
      evidence.add(new Evidence(id, interval.source(), CONFLICT_EVIDENCE, interval.from(),
          "인증된 Agent의 자산 식별 충돌 시작", "COUNTEREVIDENCE", CONFLICT_EVIDENCE + ":" + id));
    }
    evidence.sort(Comparator.comparing(Evidence::at, Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparing(Evidence::id));
    return disputed.withEvidence(evidence, disputed.gaps());
  }

  private static boolean endpointProof(Match match, Evidence receipt) {
    if (!"DIRECT".equals(receipt.relation()) || receipt.kind() == null || receipt.source() == null) return false;
    return switch (match.detectionKind()) {
      case "ACCOUNT_SEQUENCE" -> Objects.equals(match.observer(), receipt.source()) && ACCOUNT_EVENTS.contains(receipt.kind());
      case "IP_PERIODIC" -> "process.network".equals(receipt.kind());
      case "IOC_OBSERVATION" -> ENDPOINT_IOC.contains(receipt.kind());
      default -> false;
    };
  }

  private record Candidate(String id, Match match) {}
  private static final TypeReference<List<String>> IDS = new TypeReference<>() {};

  /** Rotate retained conflicts and page past unrelated P1s. A failed publication leaves its match eligible for retry. */
  @Transactional
  public List<Match> previouslyConfirmed(List<Interval> intervals, Instant now) {
    var affected = new LinkedHashMap<String,Match>();
    Instant retained = now.minus(RETENTION);
    for (Interval interval : intervals.stream().limit(INTERVAL_BATCH).toList()) {
      var cursors = db.queryForList("""
          select review_after_id from hunt_agent_binding_conflicts where source_id=? and conflict_from=? for update
          """, String.class, interval.source(), Timestamp.from(interval.from()));
      if (cursors.isEmpty()) continue;
      String cursor = cursors.getFirst();
      Instant start = interval.from().minus(WIRE_TOLERANCE);
      Instant end = interval.until() == null ? now : interval.until().plus(WIRE_TOLERANCE);
      var rows = db.query("""
          select id,match_json,flow_ids_json from hunt_priority_cases
          where merged_into is null and priority='P1' and last_seen_at>=? and first_seen_at<=? and id>?
          order by id limit ?
          """, (row, n) -> new Candidate(row.getString("id"),
          readMatch(row.getString("match_json"), row.getString("flow_ids_json"))),
          Timestamp.from(start.isBefore(retained) ? retained : start), Timestamp.from(end), cursor, CASE_BATCH + 1);
      var page = rows.subList(0, Math.min(CASE_BATCH, rows.size()));
      String next = rows.size() > CASE_BATCH ? page.getLast().id() : "";
      String previous = cursor;
      boolean matched = false;
      for (Candidate candidate : page) {
        var match = candidate.match();
        if ("CONFIRMED".equals(match.attribution()) && match.evidence().stream()
            .anyMatch(e -> endpointProof(match, e) && interval.covers(e))) {
          if (!matched) next = previous;
          matched = true;
          affected.put(candidate.id(), match);
        }
        previous = candidate.id();
      }
      db.update("""
          update hunt_agent_binding_conflicts set review_after_id=?,reviewed_at=? where source_id=? and conflict_from=?
          """, next, Timestamp.from(now), interval.source(), Timestamp.from(interval.from()));
    }
    return List.copyOf(affected.values());
  }

  private Match readMatch(String snapshot, String identifiers) {
    try {
      var m = json.readValue(snapshot, Match.class);
      var ids = identifiers == null ? List.<String>of() : json.readValue(identifiers, IDS);
      return new Match(m.groupKey(), m.title(), m.assetUid(), m.assetName(), m.sourceIp(), m.destinationIp(),
          m.observer(), m.priority(), m.confidence(), m.firstSeenAt(), m.lastSeenAt(), m.flowCount(), m.reasons(),
          m.gaps(), m.evidence(), ids, m.detectionKind(), m.subjectType(), m.subject(), m.attribution(), m.candidateAssets());
    } catch (JsonProcessingException invalid) {
      throw new IllegalStateException("자산 귀속을 재검토할 헌팅 사례를 읽을 수 없습니다.", invalid);
    }
  }
}
