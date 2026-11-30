package org.castrelyx.manager.hunt.v2;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.castrelyx.manager.auth.AuthUser;
import org.castrelyx.manager.hunt.v2.PriorityHunt.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PriorityHuntStore {
  private static final Duration RETENTION = Duration.ofDays(30);
  private static final Duration EPISODE_GAP = Duration.ofMinutes(30);
  private static final int LIST_LIMIT = 100;
  private static final int FLOW_ID_LIMIT = 8192;
  private static final String FLOW_COUNT_GAP = "보관한 연결 식별자 범위에서 확인한 최소 연결 건수입니다.";
  private static final String EVIDENCE_GAP = "대표 근거만 표시합니다.";
  private final JdbcTemplate db;
  private final ObjectMapper json;
  private final HuntWorkspace workspace;
  private final SecurityIncidentPublication incidents;
  private final HuntFollowUps followUps;
  private final Clock clock;
  private final Duration staleAfter;

  public PriorityHuntStore(JdbcTemplate db, ObjectMapper json, HuntWorkspace workspace, SecurityIncidentPublication incidents, HuntFollowUps followUps, Clock clock,
      @Value("${manager.hunt.priority-interval-ms:60000}") long intervalMillis) {
    this.db = db;
    this.json = json;
    this.workspace = workspace;
    this.incidents = incidents;
    this.followUps = followUps;
    this.clock = clock;
    this.staleAfter = Duration.ofMillis(Math.max(60000L, intervalMillis)).multipliedBy(3);
  }

  private record State(String status, String message, Instant attempt, Instant success, List<Coverage> coverage) {}

  @Transactional
  public void markDisabled() {
    State previous = state(true);
    var message = "이 Manager에서 자동 위협 헌팅이 중지되어 있습니다.";
    var lanes = previous.coverage().stream().map(lane -> lane.withState("DISABLED",message,lane.lastObservationAt())).toList();
    db.update("update hunt_priority_state set scan_status='DISABLED',scan_message=?,coverage_json=? where id=1",message,encode(lanes));
  }

  private State state(boolean lock) {
    return db.queryForObject(
        "select * from hunt_priority_state where id=1" + (lock ? " for update" : ""),
        (rs, n) -> new State(rs.getString("scan_status"), rs.getString("scan_message"),
            instant(rs, "last_attempt_at"), instant(rs, "last_success_at"), coverage(rs.getString("coverage_json"))));
  }

  @Transactional
  public void publish(Instant at, Scan scan) {
    State previous = state(true);
    Instant cutoff = latest(at, previous.attempt()).minus(RETENTION);
    purgeBefore(cutoff);
    boolean evaluated = switch (scan.status()) {
      case "PARTIAL", "READY" -> true;
      case "FAILED", "NEEDS_CONFIGURATION", "WAITING", "DELAYED" -> false;
      default -> throw new IllegalArgumentException("알 수 없는 헌팅 실행 상태입니다.");
    };
    if (evaluated || "DELAYED".equals(scan.status())) {
      var openings = new LinkedHashMap<String, Match>();
      var touched = new LinkedHashMap<String, Match>();
      for (Match match : scan.matches()) {
        if (!match.lastSeenAt().isBefore(cutoff)) saveEpisode(match, at, openings, touched);
      }
      openings.forEach((id, match) -> incidents.openOrRefresh(id, match, encode(match), at));
      touched.forEach((id,match) -> {
        String detector = "IP_PERIODIC".equals(match.detectionKind()) ? "IOC_OBSERVATION" : match.detectionKind();
        var checked = scan.measurements().stream().filter(c -> detector.equals(c.detector())).toList();
        followUps.record(id,match,at,checked);
      });
    }
    if (previous.attempt() == null || !at.isBefore(previous.attempt())) followUps.finish(at,scan.measurements());
    Instant success = evaluated ? latest(at, previous.success()) : previous.success();
    if (previous.attempt() == null || !at.isBefore(previous.attempt())) {
      db.update("update hunt_priority_state set scan_status=?,scan_message=?,last_attempt_at=?,last_success_at=?,coverage_json=? where id=1",
          scan.status(), scan.message(), Timestamp.from(at), timestamp(success), encode(updateCoverage(previous.coverage(), scan)));
    } else if (!Objects.equals(success, previous.success())) {
      db.update("update hunt_priority_state set last_success_at=? where id=1", timestamp(success));
    }
  }

  private List<Coverage> coverage(String value) {
    if (value == null) return List.of();
    try {
      return json.readValue(value, new TypeReference<>() {});
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("헌팅 입력 상태를 읽을 수 없습니다.", failure);
    }
  }

  private static List<Coverage> updateCoverage(List<Coverage> old, Scan scan) {
    var result = new LinkedHashMap<String,Coverage>();
    boolean unavailable = Set.of("FAILED","WAITING","NEEDS_CONFIGURATION").contains(scan.status());
    for (Coverage lane : old)
      result.put(lane.detector(), unavailable
          ? new Coverage(lane.detector(),scan.status(),"이번 실행에서 입력 상태를 확인하지 못했습니다.",lane.lastObservationAt()).withSuccess(lane.lastSuccessAt())
          : lane);
    for (Coverage lane : scan.coverage()) {
      var previous = result.get(lane.detector());
      Instant observation = lane.lastObservationAt();
      if (previous != null && previous.lastObservationAt() != null)
        observation = latest(previous.lastObservationAt(), observation);
      var updated = lane.withState(lane.status(), lane.message(), observation);
      if (previous != null && previous.lastSuccessAt() != null) updated = updated.withSuccess(latest(previous.lastSuccessAt(),lane.lastSuccessAt()));
      result.put(lane.detector(), updated);
    }
    return List.copyOf(result.values());
  }

  /** Runs at the beginning of the hourly retention transaction, even when the scanner is disabled. */
  void expire(Instant now) {
    state(true);
    purgeBefore(now.minus(RETENTION));
  }

  private void purgeBefore(Instant cutoff) {
    db.update("delete from hunt_priority_cases where merged_into is null and last_seen_at<?",
        Timestamp.from(cutoff));
    followUps.expire(cutoff);
  }

  private static final String GROUP_MEMBER = """
      exists(select 1 from hunt_priority_groups g where g.case_id=c.id and g.group_key=? and g.detector=?)
      """;

  private void saveEpisode(Match incoming, Instant at, Map<String, Match> openings, Map<String, Match> touched) {
    var roots = new LinkedHashMap<String,Item>();
    var groupMatches = db.query(
        "select c.*, " + GROUP_MEMBER + " as known_member from hunt_priority_cases c where c.merged_into is null "
            + "and (c.group_key=? or " + GROUP_MEMBER + ") and c.last_seen_at>=? and c.first_seen_at<=? order by c.first_seen_at,c.id",
        (rs, n) -> {
          var item = storedItem(rs);
          boolean member = rs.getBoolean("known_member");
          return ((member || incoming.groupKey().equals(item.match().groupKey()))
              && incoming.detectionKind().equals(item.match().detectionKind()))
              || (member && confirmed(incoming) && confirmed(item.match()) && incoming.assetUid().equals(item.match().assetUid()))
              || strongLink(incoming, item.match()) ? item : null;
        }, incoming.groupKey(), incoming.detectionKind(), incoming.groupKey(), incoming.groupKey(), incoming.detectionKind(),
        Timestamp.from(incoming.firstSeenAt().minus(EPISODE_GAP)), Timestamp.from(incoming.lastSeenAt().plus(EPISODE_GAP)));
    for (Item item : groupMatches) if (item != null) roots.put(item.id(), item);
    var keys = direct(incoming).stream().map(Origin::digest).toList();
    if (confirmed(incoming) && !keys.isEmpty()) {
      var params = new ArrayList<Object>(List.of(scopeKey(incoming), Timestamp.from(incoming.firstSeenAt()),
          Timestamp.from(incoming.lastSeenAt())));
      params.addAll(keys);
      String placeholders = String.join(",", Collections.nCopies(keys.size(),"?"));
      // Separate indexed current receipts from pre-V18 cases that have never been republished.
      String base = "select c.* from hunt_priority_cases c where c.merged_into is null and c.asset_key=? and c.last_seen_at>=? and c.first_seen_at<=? and ";
      var overlapping = db.query(
          base + "exists(select 1 from hunt_priority_origins o where o.case_id=c.id and o.origin_key in (" + placeholders + ")) order by c.first_seen_at,c.id",
          (rs, n) -> storedItem(rs), params.toArray());
      overlapping.addAll(db.query(base + "not exists(select 1 from hunt_priority_groups g where g.case_id=c.id) order by c.last_seen_at desc,c.id limit 100",
          (rs,n) -> storedItem(rs), params.subList(0,3).toArray()));
      for (Item item : overlapping)
        if ((!incoming.detectionKind().equals(item.match().detectionKind()) || sameAccount(incoming,item.match()))
            && strongLink(incoming, item.match()))
          roots.put(item.id(), item);
    }
    if ("ACCOUNT_SEQUENCE".equals(incoming.detectionKind()) && !keys.isEmpty()) {
      var params = new ArrayList<Object>(List.of(Timestamp.from(incoming.firstSeenAt()),Timestamp.from(incoming.lastSeenAt())));
      params.addAll(keys);
      String markers = String.join(",",Collections.nCopies(keys.size(),"?"));
      var overlapping = db.query("select c.* from hunt_priority_cases c where c.merged_into is null "
          + "and c.last_seen_at>=? and c.first_seen_at<=? and exists(select 1 from hunt_priority_origins o "
          + "where o.case_id=c.id and o.origin_key in (" + markers + "))",(rs,n) -> storedItem(rs),params.toArray());
      for (var item : overlapping) if (sameAccount(incoming,item.match())) roots.put(item.id(),item);
    }
    var ordered = roots.values().stream().sorted(Comparator.comparing((Item item) -> item.match().firstSeenAt())
        .thenComparing(Item::id)).toList();
    boolean contradicts = "AMBIGUOUS".equals(incoming.attribution()) || confirmed(incoming) && ordered.stream()
        .anyMatch(root -> confirmed(root.match()) && !root.match().assetUid().equals(incoming.assetUid()));
    String dispute = contradicts ? disputeKey(incoming) : null;
    if (dispute != null && ordered.size() == 1 && confirmed(ordered.getFirst().match())
        && !db.queryForList("select case_id from hunt_priority_disputes where case_id=? and evidence_key=? and resolved_at is not null",
            String.class,ordered.getFirst().id(),dispute).isEmpty()) return;
    var matches = new ArrayList<Match>();
    ordered.forEach(root -> matches.add(root.match()));
    matches.add(incoming);
    Match combined = combine(matches,ordered,at);
    String id = ordered.isEmpty() ? UUID.randomUUID().toString() : ordered.getFirst().id();
    touched.put(id,combined);
    if (roots.isEmpty()) {
      db.update("insert into hunt_priority_cases(id,group_key,first_seen_at,last_seen_at,priority,asset_key,match_json,flow_ids_json,change_reason,changed_at) values(?,?,?,?,?,?,?,?,?,?)",
          id, combined.groupKey(), Timestamp.from(combined.firstSeenAt()), Timestamp.from(combined.lastSeenAt()),
          combined.priority(), scopeKey(combined), encode(combined), encode(combined.flowIds()), confirmed(combined) ? "영향 자산 최초 탐지" : "최초 탐지", Timestamp.from(at));
      group(id, incoming.groupKey(), incoming.detectionKind());
      indexOrigins(id, combined);
      if (dispute != null) rememberDispute(id,dispute);
      if ("AMBIGUOUS".equals(combined.attribution())) rememberEndpoints(id,matches);
      incidents.reconcile(openings, id, ordered, incoming, combined);
      return;
    }
    db.update("update hunt_priority_cases set first_seen_at=?,last_seen_at=?,priority=?,asset_key=?,match_json=?,flow_ids_json=? where id=?",
        Timestamp.from(combined.firstSeenAt()), Timestamp.from(combined.lastSeenAt()), combined.priority(),
        scopeKey(combined), encode(combined), encode(combined.flowIds()), id);
    var old = ordered.getFirst();
    String reason = null;
    if (confirmed(combined) && !confirmed(old.match())) reason = "영향 자산 확인";
    if (combined.priority().compareTo(old.match().priority()) < 0)
      reason = reason == null ? "우선순위 상승" : "영향 자산 확인 · 우선순위 상승";
    if ("AMBIGUOUS".equals(combined.attribution()) && !"AMBIGUOUS".equals(old.match().attribution())) reason = "자산 귀속 재검토";
    if ("P2".equals(old.match().priority()) && "P3".equals(combined.priority())
        && PriorityHuntNovelDetector.KIND.equals(combined.detectionKind())) reason = "이전 방문 확인";
    if (reason == null && combined.evidence().stream().anyMatch(e -> !old.match().evidence().contains(e))) reason = "새 근거 확인";
    if (reason != null) db.update("update hunt_priority_cases set change_reason=?,changed_at=? where id=?", reason,
        Timestamp.from(latest(at, old.changedAt())), id);
    group(id, old.match().groupKey(), old.match().detectionKind());
    group(id, incoming.groupKey(), incoming.detectionKind());
    indexOrigins(id, combined);
    for (var root : ordered.subList(1, ordered.size())) {
      touched.remove(root.id());
      followUps.merge(root.id(),id);
      var disputes = db.queryForList("select evidence_key,resolved_at from hunt_priority_disputes where case_id=?",root.id());
      for (var row : disputes) db.update("""
          insert into hunt_priority_disputes(case_id,evidence_key,resolved_at) values(?,?,?)
          on duplicate key update resolved_at=case when resolved_at is null or values(resolved_at) is null then null
            else least(resolved_at,values(resolved_at)) end
          """,id,row.get("evidence_key"),row.get("resolved_at"));
      db.update("delete from hunt_priority_disputes where case_id=?",root.id());
      var previousOrigins = db.queryForList("select origin_key from hunt_priority_disputed_origins where case_id=?",String.class,root.id());
      for (String origin : previousOrigins) rememberEndpoint(id,origin);
      db.update("delete from hunt_priority_disputed_origins where case_id=?",root.id());
      group(id, root.match().groupKey(), root.match().detectionKind());
      db.query("select group_key,detector from hunt_priority_groups where case_id=?", (rs,n) -> List.of(rs.getString(1),rs.getString(2)), root.id())
          .forEach(member -> group(id, member.getFirst(), member.getLast()));
      db.update("delete from hunt_priority_groups where case_id=?", root.id());
      db.update("delete from hunt_priority_origins where case_id=?", root.id());
      // Preserve old public IDs and any investigations created before late evidence joined the episodes.
      db.update("update hunt_priority_cases set merged_into=? where merged_into=?", id, root.id());
      db.update("update hunt_priority_cases set merged_into=?,asset_key=null,match_json=null,flow_ids_json=null where id=?", id, root.id());
    }
    if (dispute != null && "AMBIGUOUS".equals(combined.attribution())) rememberDispute(id,dispute);
    if ("AMBIGUOUS".equals(combined.attribution())) rememberEndpoints(id,matches);
    if (confirmed(combined) && ordered.stream().anyMatch(root -> "AMBIGUOUS".equals(root.match().attribution())))
      db.update("update hunt_priority_disputes set resolved_at=? where case_id=? and resolved_at is null",Timestamp.from(at),id);
    incidents.reconcile(openings, id, ordered, incoming, combined);
  }

  private String disputeKey(Match match) {
    var observations = direct(match).stream().map(Origin::digest).sorted().toList();
    var conflicts = match.evidence().stream().filter(e -> "asset.binding.conflict".equals(e.kind())
        && "COUNTEREVIDENCE".equals(e.relation())).map(Evidence::originId).distinct().sorted().toList();
    return HuntWorkspace.hash(encode(List.of(match.groupKey(),match.detectionKind(),match.attribution(),
        Objects.toString(match.assetUid(),""),new TreeSet<>(match.candidateAssets()),observations,conflicts)));
  }

  private void rememberDispute(String caseId,String key) {
    db.update("insert into hunt_priority_disputes(case_id,evidence_key) values(?,?) on duplicate key update resolved_at=null",caseId,key);
  }

  private static List<String> endpointOrigins(Match match) {
    return match.evidence().stream().filter(e -> "DIRECT".equals(e.relation()) && "process.network".equals(e.kind()))
        .map(e -> new Origin(e.source(),e.originId(),e.at()).digest()).distinct().toList();
  }

  private void rememberEndpoint(String caseId,String key) {
    db.update("insert into hunt_priority_disputed_origins(case_id,origin_key) values(?,?) on duplicate key update origin_key=values(origin_key)",caseId,key);
  }

  private void rememberEndpoints(String caseId,List<Match> matches) {
    matches.stream().flatMap(m -> endpointOrigins(m).stream()).distinct().forEach(key -> rememberEndpoint(caseId,key));
  }

  private boolean newEndpointProof(Item root,Match incoming) {
    var known = db.queryForList("select origin_key from hunt_priority_disputed_origins where case_id=?",String.class,root.id());
    if (!known.isEmpty()) return endpointOrigins(incoming).stream().anyMatch(key -> !known.contains(key));
    return incoming.evidence().stream().anyMatch(e -> "DIRECT".equals(e.relation()) && "process.network".equals(e.kind())
        && e.at().isAfter(root.match().lastSeenAt()));
  }

  private Item storedItem(ResultSet rs) throws SQLException {
    return new Item(rs.getString("id"), withIds(decode(rs.getString("match_json")), ids(rs.getString("flow_ids_json"))),
        List.of(), rs.getString("change_reason"), instant(rs,"changed_at"));
  }

  private void group(String id, String key, String detector) {
    if (db.queryForList("select case_id from hunt_priority_groups where case_id=? and group_key=? and detector=?",
        String.class, id, key, detector).isEmpty())
      db.update("insert into hunt_priority_groups(case_id,group_key,detector) values(?,?,?)", id, key, detector);
  }

  private static boolean confirmed(Match match) {
    return "CONFIRMED".equals(match.attribution()) && match.assetUid() != null && !match.assetUid().isBlank();
  }

  private static String scopeKey(Match match) {
    return confirmed(match) ? assetKey(match.assetUid()) : null;
  }

  private record Origin(String source, String id, Instant at) {
    String digest() {
      return HuntWorkspace.hash(source.length() + ":" + source + id.length() + ":" + id + ":" + at);
    }
  }

  private void indexOrigins(String id, Match match) {
    db.update("delete from hunt_priority_origins where case_id=?", id);
    if (confirmed(match) || "ACCOUNT_SEQUENCE".equals(match.detectionKind())) {
      for (Origin origin : direct(match))
        db.update("insert into hunt_priority_origins(case_id,origin_key) values(?,?)", id, origin.digest());
    }
  }

  private static Set<Origin> direct(Match match) {
    return direct(match,false);
  }

  private static Set<Origin> direct(Match match, boolean wireOnly) {
    var result = new HashSet<Origin>();
    for (Evidence item : match.evidence())
      if ((!wireOnly || "zeek.conn".equals(item.kind())) && "DIRECT".equals(item.relation())
          && !indicator(item) && item.originId() != null && !item.originId().isBlank()) {
        String legacy = item.source() + ":" + item.id();
        result.add(new Origin(item.source(), legacy.equals(item.originId()) ? legacy + ":" + item.at() : item.originId(), item.at()));
      }
    return result;
  }

  private static boolean strongLink(Match a, Match b) {
    if (sameAccount(a,b)) return !Collections.disjoint(direct(a),direct(b));
    if (a.firstSeenAt().isAfter(b.lastSeenAt()) || b.firstSeenAt().isAfter(a.lastSeenAt())
        || incompatible(a.sourceIp(), b.sourceIp()) || incompatible(a.destinationIp(), b.destinationIp())
        || (Objects.equals(a.subjectType(), b.subjectType()) && incompatible(a.subject(), b.subject()))) return false;
    if (confirmed(a) && confirmed(b)) return a.assetUid().equals(b.assetUid()) && !Collections.disjoint(direct(a), direct(b));
    // One Router connection can appear in the specific periodic detector and its generic IOC lane.
    // Absorb only that wire observation without inferring ownership of other sources or events.
    if (!Set.of("UNKNOWN","CONFIRMED").contains(a.attribution()) || !Set.of("UNKNOWN","CONFIRMED").contains(b.attribution())
        || !a.groupKey().equals(b.groupKey()) || !Objects.equals(a.observer(),b.observer())
        || a.observer() == null || a.observer().isBlank()
        || !Objects.equals(a.sourceIp(),b.sourceIp()) || !Objects.equals(a.destinationIp(),b.destinationIp())
        || a.detectionKind().equals(b.detectionKind())
        || !List.of(a.detectionKind(),b.detectionKind()).containsAll(List.of("IP_PERIODIC","IOC_OBSERVATION"))) return false;
    return !Collections.disjoint(direct(a,true),direct(b,true));
  }

  private static boolean incompatible(String a, String b) {
    return a != null && !a.isBlank() && b != null && !b.isBlank() && !a.equals(b);
  }

  private static boolean sameAccount(Match a, Match b) {
    return "ACCOUNT_SEQUENCE".equals(a.detectionKind()) && a.detectionKind().equals(b.detectionKind())
        && a.subject() != null && a.subject().equals(b.subject()) && a.observer() != null && a.observer().equals(b.observer())
        && (confirmed(a) && confirmed(b) ? a.assetUid().equals(b.assetUid())
            : !Collections.disjoint(a.flowIds(),b.flowIds()))
        && !Collections.disjoint(direct(a),direct(b));
  }

  private static boolean indicator(Evidence item) {
    return item.kind().startsWith("indicator.");
  }

  private record EvidenceKey(String source, String id, Instant at, Evidence indicatorRevision) {
    static EvidenceKey of(Evidence item) {
      // Operational alarm instances span windows; a canonical raw ID can instead recur at another time.
      return new EvidenceKey(item.source(), item.id(), "OPERATIONAL_ALERT".equals(item.kind()) ? null : item.at(),
          indicator(item) ? item : null);
    }
  }

  private Match combine(List<Match> matches, List<Item> roots, Instant at) {
    var distinctAssets = new HashSet<String>();
    var flowIds = new LinkedHashSet<String>();
    var evidence = new TreeMap<String, Map<EvidenceKey, Evidence>>();
    var derivedOrigins = new HashSet<String>();
    var candidates = new LinkedHashSet<String>();
    var reasons = new LinkedHashSet<String>();
    int minCount = 0;
    boolean truncated = false;
    boolean conflict = false;
    Instant first = matches.getFirst().firstSeenAt(), last = matches.getFirst().lastSeenAt();
    Match best = matches.getFirst();
    for (Match match : matches) if (stronger(match,best)) best = match;
    Match incoming = matches.getLast();
    boolean freshProof = confirmed(incoming) && "P1".equals(incoming.priority())
        && ("IP_PERIODIC".equals(incoming.detectionKind()) || PriorityHuntAccountDetector.verifiedP1(incoming))
        && !roots.isEmpty() && roots.stream().allMatch(root -> {
          Match old = root.match();
          if (!"AMBIGUOUS".equals(old.attribution())) return confirmed(old) && incoming.assetUid().equals(old.assetUid());
          return incoming.detectionKind().equals(old.detectionKind()) && incoming.groupKey().equals(old.groupKey())
              && at.isAfter(root.changedAt()) && newEndpointProof(root,incoming);
        });
    for (Match match : matches) {
      if (!freshProof || !"AMBIGUOUS".equals(match.attribution())) reasons.addAll(match.reasons());
      candidates.addAll(match.candidateAssets());
      if (confirmed(match)) distinctAssets.add(match.assetUid());
      if (!freshProof || match == incoming)
        conflict |= match.gaps().contains(PriorityHuntCorrelator.ATTRIBUTION_CONFLICT) || "AMBIGUOUS".equals(match.attribution());
      if (match.firstSeenAt().isBefore(first)) first = match.firstSeenAt();
      last = latest(last, match.lastSeenAt());
      // Periodic units are qualifying wire connections, account units are chain events. A related
      // endpoint observation accompanies the case without becoming another qualifying wire connection.
      if (best.detectionKind().equals(match.detectionKind())) {
        minCount = Math.max(minCount, match.flowCount());
        truncated |= match.gaps().contains(FLOW_COUNT_GAP) || match.flowCount() > match.flowIds().size();
        for (String flowId : match.flowIds()) {
          if (flowIds.size() < FLOW_ID_LIMIT) flowIds.add(flowId);
          else if (!flowIds.contains(flowId)) truncated = true;
        }
      }
      for (Evidence item : match.evidence()) {
        if ("DERIVED".equals(item.relation()) && !derivedOrigins.add(item.originId())) continue;
        // An indicator can keep its feed ID across edits to confidence, validity or acquisition time.
        evidence.computeIfAbsent(item.kind(), kind -> new LinkedHashMap<>())
            .merge(EvidenceKey.of(item), item,
                (old, added) -> relationRank(added) > relationRank(old) ? added : old);
      }
    }
    conflict |= distinctAssets.size() > 1;
    boolean revoke = conflict && !distinctAssets.isEmpty();
    var gaps = new LinkedHashSet<String>(best.gaps());
    if (conflict) {
      evidence.keySet().removeAll(Set.of("process.network", "OPERATIONAL_ALERT"));
      candidates.addAll(distinctAssets);
      gaps.clear();
      matches.stream().filter(match -> !confirmed(match)).forEach(match -> gaps.addAll(match.gaps()));
      gaps.add(PriorityHuntCorrelator.ATTRIBUTION_CONFLICT);
    } else if (best.assetUid() != null && Math.max(minCount, flowIds.size()) > best.flowCount()) {
      gaps.add("여러 탐지 구간의 연결을 합산했습니다. 자산 귀속은 Agent 근거가 있는 연결에서 확인했습니다.");
    }
    if (matches.stream().anyMatch(match -> match.gaps().contains(EVIDENCE_GAP))) gaps.add(EVIDENCE_GAP);
    if (truncated) gaps.add(FLOW_COUNT_GAP);
    var sample = new ArrayList<Evidence>();
    int sampleLimit = "FIREWALL_ACCESS".equals(best.detectionKind()) ? 24 : 8;
    for (var byId : evidence.values()) {
      var items = byId.values().stream().sorted(Comparator.comparing(Evidence::at).thenComparing(Evidence::id)).toList();
      if (items.size() <= sampleLimit) sample.addAll(items);
      else {
        // Keep the strongest window's corroborating evidence together, including its matching wire event.
        var retained = new LinkedHashSet<Evidence>();
        if (indicator(items.getFirst())) retained.add(items.getLast());
        for (Evidence item : best.evidence()) {
          Evidence resolved = byId.get(EvidenceKey.of(item));
          if (item.kind().equals(items.getFirst().kind()) && resolved != null && retained.size() < sampleLimit) retained.add(resolved);
        }
        for (int i = 0; retained.size() < sampleLimit && i < items.size(); i++) {
          retained.add(items.get(i));
          if (retained.size() < sampleLimit) retained.add(items.get(items.size() - i - 1));
        }
        sample.addAll(retained);
        gaps.add(EVIDENCE_GAP);
      }
    }
    boolean explained = PriorityHuntNovelDetector.KIND.equals(best.detectionKind()) && matches.stream().allMatch(m ->
        PriorityHuntNovelDetector.KIND.equals(m.detectionKind()) && incoming.groupKey().equals(m.groupKey())
            && Objects.equals(incoming.observer(),m.observer()) && Objects.equals(incoming.sourceIp(),m.sourceIp())
            && Objects.equals(incoming.destinationIp(),m.destinationIp()))
        && sample.stream().anyMatch(e -> "activity.explained".equals(e.kind()) && "COUNTEREVIDENCE".equals(e.relation())
            && Objects.equals(incoming.observer(),e.source()) && e.at().isBefore(incoming.firstSeenAt()));
    var combined = new Match(best.groupKey(), revoke ? "자산 귀속 재확인이 필요한 조사 후보" : best.title(),
        conflict ? null : best.assetUid(), conflict ? null : best.assetName(),
        best.sourceIp(), best.destinationIp(), best.observer(),
        conflict && "P1".equals(best.priority()) ? "P2" : best.priority(), conflict && "P1".equals(best.priority()) ? "MEDIUM" : best.confidence(),
        first, last, Math.max(minCount, flowIds.size()),
        revoke ? List.of("관측 근거는 있으나 영향 자산을 단일 자산으로 확정할 수 없습니다.") : List.copyOf(reasons),
        List.copyOf(gaps), List.copyOf(sample), List.copyOf(flowIds), best.detectionKind(), best.subjectType(),
        best.subject(), conflict ? "AMBIGUOUS" : best.attribution(),
        confirmed(best) && !conflict ? List.of() : candidates.stream().sorted().limit(32).toList());
    if (!explained) return combined;
    return new Match(combined.groupKey(),"기존 방문 목적지의 주기적 통신",combined.assetUid(),combined.assetName(),
        combined.sourceIp(),combined.destinationIp(),combined.observer(),"P3","LOW",first,last,combined.flowCount(),
        List.of("같은 센서와 출발지에서 이 목적지의 이전 방문을 확인했습니다."),List.of(),
        sample.stream().filter(e -> !PriorityHuntNovelDetector.BASELINE.equals(e.kind())).toList(),combined.flowIds(),
        combined.detectionKind(),combined.subjectType(),combined.subject(),combined.attribution(),combined.candidateAssets());
  }

  private static int relationRank(Evidence evidence) {
    return switch (evidence.relation()) {
      case "DIRECT" -> 2;
      case "DERIVED" -> 1;
      default -> 0;
    };
  }

  private static boolean stronger(Match a, Match b) {
    int priority = a.priority().compareTo(b.priority());
    if (priority != 0) return priority < 0;
    if (confirmed(a) != confirmed(b)) return confirmed(a);
    if (!a.attribution().equals(b.attribution()) && List.of(a.attribution(),b.attribution())
        .containsAll(List.of("UNKNOWN","CANDIDATE"))) return "CANDIDATE".equals(a.attribution());
    if (!a.detectionKind().equals(b.detectionKind()) && List.of(a.detectionKind(),b.detectionKind())
        .containsAll(List.of("IP_PERIODIC","IOC_OBSERVATION"))) return "IP_PERIODIC".equals(a.detectionKind());
    return !a.lastSeenAt().isBefore(b.lastSeenAt());
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public PriorityHunt.Queue latestScan() {
    State state = state(false);
    String status = state.status(), message = state.message();
    List<Coverage> coverage = state.coverage();
    if (Set.of("READY", "PARTIAL").contains(status) && state.attempt() != null
        && Duration.between(state.attempt(), clock.instant()).compareTo(staleAfter) > 0) {
      status = "DELAYED";
      message += " 자동 분석 갱신 지연 · 마지막 실행 시각을 확인하세요.";
      coverage = coverage.stream().map(lane -> Set.of("PARTIAL","READY").contains(lane.status())
          ? lane.withState("DELAYED","자동 분석 갱신 지연",lane.lastObservationAt()) : lane).toList();
    }
    return new PriorityHunt.Queue(status, message, state.attempt(), state.success(), List.of(), coverage);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public PriorityHunt.Queue list(String assetUid) {
    var state = latestScan();
    boolean scoped = assetUid != null && !assetUid.isBlank();
    Instant now = clock.instant();
    Timestamp cutoff = Timestamp.from(now.minus(RETENTION));
    var rows = db.query(
        "select id,match_json,change_reason,changed_at from hunt_priority_cases where merged_into is null and last_seen_at>=?"
            + (scoped ? " and asset_key=?" : "") + " order by priority,case when change_reason in ('영향 자산 최초 탐지','영향 자산 확인','우선순위 상승','영향 자산 확인 · 우선순위 상승') and changed_at>last_seen_at then changed_at else last_seen_at end desc,last_seen_at desc,id limit " + (LIST_LIMIT + 1),
        (rs, n) -> new Item(rs.getString("id"), decode(rs.getString("match_json")), List.of(), rs.getString("change_reason"), instant(rs,"changed_at")),
        scoped ? new Object[]{cutoff, assetKey(assetUid)} : new Object[]{cutoff});
    String status = state.status(), message = state.message();
    if (rows.size() > LIST_LIMIT) message += " 우선순위와 최근 관측 시각 기준 상위 " + LIST_LIMIT + "건만 표시합니다.";
    var visible = rows.subList(0, Math.min(rows.size(), LIST_LIMIT));
    var linked = visible.stream().map(item -> new Item(item.id(), item.match(), visible.stream()
        .filter(other -> !item.id().equals(other.id()) && related(item.match(), other.match()))
        .limit(8).map(Item::id).toList(), item.changeReason(), item.changedAt())).toList();
    return new PriorityHunt.Queue(status, message, state.lastAttemptAt(), state.lastSuccessAt(), linked, state.coverage());
  }

  static boolean related(Match a, Match b) {
    if (a.lastSeenAt().plus(EPISODE_GAP).isBefore(b.firstSeenAt()) || b.lastSeenAt().plus(EPISODE_GAP).isBefore(a.firstSeenAt())) return false;
    if (confirmed(a) && confirmed(b) && a.assetUid().equals(b.assetUid())) return true;
    return Set.of("ip","domain","sha256","tls_fingerprint").contains(a.subjectType())
        && a.subject() != null && !a.subject().isBlank() && a.subject().equals(b.subject())
        && a.subjectType().equals(b.subjectType()) && a.evidence().stream().anyMatch(PriorityHuntStore::indicator)
        && b.evidence().stream().anyMatch(PriorityHuntStore::indicator);
  }

  @Transactional
  public String investigate(String id, AuthUser user) {
    HuntWorkspace.mutate(user);
    // Use publication's lock order so a click and a late episode merge resolve to one canonical investigation.
    state(true);
    var roots = db.queryForList(
        "select root.id from hunt_priority_cases c join hunt_priority_cases root on root.id=coalesce(c.merged_into,c.id) where c.id=? and root.last_seen_at>=?",
        String.class, id, Timestamp.from(clock.instant().minus(RETENTION)));
    if (roots.isEmpty()) throw new IllegalArgumentException("자동 헌팅 후보를 찾을 수 없습니다.");
    String root = roots.getFirst();
    var existing = db.queryForList(
        "select i.investigation_id from hunt_priority_investigations i join hunt_priority_cases c on c.id=i.case_id where coalesce(c.merged_into,c.id)=? and i.owner_id=? order by case when i.case_id=? then 0 else 1 end,i.investigation_id limit 1",
        String.class, root, user.id(), id);
    if (!existing.isEmpty()) return workspace.get(existing.getFirst(), user).id();
    Match match = decode(db.queryForObject("select match_json from hunt_priority_cases where id=?", String.class, root));
    var body = Map.<String, Object>of("status", "INVESTIGATING", "verdict", "UNDETERMINED",
        "hypothesis", "조사 가설 · " + match.title(), "notes", String.join("\n", match.reasons()) +
            (match.gaps().isEmpty() ? "" : "\n\n확인할 사항\n" + String.join("\n", match.gaps())));
    var created = workspace.save("investigation", null, new HuntWorkspace.Save(match.title(), false, body, 0), user);
    var snapshot = Map.<String,Object>of("schemaVersion", "priority-hunt-1", "priorityCaseId", root, "candidate", match);
    workspace.pinSnapshot(created, null, HuntWorkspace.hash("priority-case:" + root), snapshot, user);
    db.update("insert into hunt_priority_investigations(case_id,owner_id,investigation_id) values(?,?,?)", root, user.id(), created.id());
    return created.id();
  }

  private static Match withIds(Match m, List<String> flowIds) {
    return new Match(m.groupKey(), m.title(), m.assetUid(), m.assetName(), m.sourceIp(), m.destinationIp(),
        m.observer(), m.priority(), m.confidence(), m.firstSeenAt(), m.lastSeenAt(), m.flowCount(),
        m.reasons(), m.gaps(), m.evidence(), flowIds, m.detectionKind(), m.subjectType(), m.subject(), m.attribution(),
        m.candidateAssets());
  }

  private String encode(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (JsonProcessingException error) {
      throw new IllegalStateException("헌팅 후보를 저장할 수 없습니다.", error);
    }
  }

  private Match decode(String value) {
    try {
      return json.readValue(value, Match.class);
    } catch (JsonProcessingException error) {
      throw new IllegalStateException("저장된 헌팅 후보를 읽을 수 없습니다.", error);
    }
  }

  private List<String> ids(String value) {
    try {
      return json.readValue(value, new TypeReference<>() {});
    } catch (JsonProcessingException error) {
      throw new IllegalStateException("헌팅 후보의 연결 식별자를 읽을 수 없습니다.", error);
    }
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    var value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }

  private static Timestamp timestamp(Instant at) {
    return at == null ? null : Timestamp.from(at);
  }

  private static String assetKey(String uid) {
    return uid == null ? null : HuntWorkspace.hash(uid);
  }

  private static Instant latest(Instant a, Instant b) {
    return b == null || a.isAfter(b) ? a : b;
  }
}
