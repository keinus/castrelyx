package org.castrelyx.manager.hunt.v2;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.castrelyx.manager.asset.AgentAssetHistory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Time-scoped inventory candidates for wire evidence and previously confirmed Agent bindings. */
@Component
public class PriorityHuntAttribution {
  private static final int CANDIDATE_LIMIT = 8;
  private static final int HISTORY_LIMIT = 20_000;
  private static final int BATCH_SIZE = 64;
  private static final Set<String> WIRE_CLIENT_EVENTS = Set.of(
      "zeek.conn", "zeek.dns", "zeek.ssl", "zeek.http", "suricata.dns", "suricata.tls", "suricata.http");
  private static final String ADDRESS_CANDIDATES = """
      select * from (
        select %d as match_index, a.asset_uid
        from hunt_agent_address_history h
        join assets a on a.id = h.asset_id
        where h.ip_address = ? and h.valid_from <= ? and h.valid_until > ?
          and h.valid_from < h.valid_until
        group by a.asset_uid
        order by a.asset_uid
        limit %d
      ) address_candidates
      """;

  private final JdbcTemplate db;

  public PriorityHuntAttribution(JdbcTemplate db) {
    this.db = db;
  }

  public List<PriorityHunt.Binding> historicalBindings(Instant from, Instant until) {
    return bindingHistory(from, until).bindings();
  }

  public record BindingHistory(List<PriorityHunt.Binding> bindings, boolean truncated) {}

  public BindingHistory bindingHistory(Instant from, Instant until) {
    if (!from.isBefore(until)) return new BindingHistory(List.of(), false);
    var history = db.query("""
        select h.source_id, a.asset_uid, h.bound_at, h.until_at
        from hunt_agent_binding_history h
        join assets a on a.id = h.asset_id
        where h.until_at > ? and h.bound_at < ? and h.bound_at < h.until_at
        order by h.until_at desc, h.source_id, h.bound_at desc
        limit ?
        """, (row, n) -> new PriorityHunt.Binding(row.getString("source_id"), row.getString("asset_uid"),
        row.getTimestamp("bound_at").toInstant(), row.getTimestamp("until_at").toInstant()),
        Timestamp.from(from), Timestamp.from(until), HISTORY_LIMIT + 1);
    // Do not evaluate endpoints against an incomplete set of historical ownership intervals.
    return history.size() <= HISTORY_LIMIT ? new BindingHistory(List.copyOf(history), false)
        : new BindingHistory(List.of(), true);
  }

  public List<PriorityHunt.Match> resolve(List<PriorityHunt.Match> matches) {
    var scopes = new ArrayList<AddressScope>();
    var resolved = new ArrayList<>(matches);
    for (int index = 0; index < matches.size(); index++) {
      var match = matches.get(index);
      if ("UNKNOWN".equals(match.attribution()) && match.gaps().contains(PriorityHuntCorrelator.ATTRIBUTION_CONFLICT)) {
        resolved.set(index, match.withAttribution(null, null, "AMBIGUOUS", match.candidateAssets(), null, null));
      }
      String ip = wireAddress(match);
      if (ip != null && match.firstSeenAt() != null && match.lastSeenAt() != null
          && !match.firstSeenAt().isAfter(match.lastSeenAt())) {
        scopes.add(new AddressScope(index, ip, match.firstSeenAt(), match.lastSeenAt()));
      }
    }
    for (int offset = 0; offset < scopes.size(); offset += BATCH_SIZE) {
      var batch = scopes.subList(offset, Math.min(offset + BATCH_SIZE, scopes.size()));
      candidates(batch).forEach((index, assets) -> resolved.set(index, resolve(resolved.get(index), assets)));
    }
    return List.copyOf(resolved);
  }

  private Map<Integer, List<String>> candidates(List<AddressScope> batch) {
    var queries = new ArrayList<String>(batch.size());
    var params = new ArrayList<Object>(batch.size() * 3);
    for (var scope : batch) {
      queries.add(ADDRESS_CANDIDATES.formatted(scope.index(), CANDIDATE_LIMIT + 1));
      params.add(scope.ip());
      params.add(Timestamp.from(scope.last()));
      params.add(Timestamp.from(scope.first()));
    }
    var byMatch = new HashMap<Integer, List<String>>();
    db.query(String.join(" union all ", queries), row -> {
      byMatch.computeIfAbsent(row.getInt("match_index"), ignored -> new ArrayList<>())
          .add(row.getString("asset_uid"));
    }, params.toArray());
    return byMatch;
  }

  private static PriorityHunt.Match resolve(PriorityHunt.Match match, List<String> candidates) {
    var uids = new TreeSet<>(match.candidateAssets());
    uids.addAll(candidates);
    boolean confirmed = "CONFIRMED".equals(match.attribution());
    if (confirmed && match.assetUid() != null && uids.size() == 1 && uids.contains(match.assetUid())) {
      return match;
    }
    if (confirmed && match.assetUid() != null) uids.add(match.assetUid());

    boolean ambiguous = confirmed || uids.size() > 1 || "AMBIGUOUS".equals(match.attribution());
    String gap = ambiguous
        ? "같은 주소에 여러 자산이 대응하거나 연결의 Agent 근거와 주소 이력이 충돌합니다. NAT 및 관측 영역을 확인하세요."
        : "주소 이력만으로 연결을 발생시킨 자산을 확정할 수 없습니다. NAT 및 관측 영역을 확인하세요.";
    if (uids.size() > CANDIDATE_LIMIT) gap += " 자산 후보는 최대 8개까지 표시됩니다.";
    return match.withAttribution(null, null, ambiguous ? "AMBIGUOUS" : "CANDIDATE",
        uids.stream().limit(CANDIDATE_LIMIT).toList(),
        "관측 구간의 Agent 주소 이력에서 등록 자산 후보를 찾았습니다.", gap);
  }

  private static String wireAddress(PriorityHunt.Match match) {
    if (!Set.of("IP_PERIODIC", "IOC_OBSERVATION", PriorityHuntNovelDetector.KIND).contains(match.detectionKind())) {
      return null;
    }
    // File metadata can describe either sender or recipient without proving the local endpoint.
    boolean wire = match.evidence().stream().anyMatch(e -> e.kind() != null && WIRE_CLIENT_EVENTS.contains(e.kind()));
    return wire ? AgentAssetHistory.canonicalAddress(match.sourceIp()) : null;
  }

  private record AddressScope(int index, String ip, Instant first, Instant last) {}
}
