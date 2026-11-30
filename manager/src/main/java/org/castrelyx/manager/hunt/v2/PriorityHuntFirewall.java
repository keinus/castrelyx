package org.castrelyx.manager.hunt.v2;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.castrelyx.manager.asset.Asset;
import org.castrelyx.manager.hunt.v2.FirewallAccessDetector.Event;
import org.castrelyx.manager.hunt.v2.FirewallAccessDetector.Role;
import org.castrelyx.manager.hunt.v2.FirewallAccessDetector.Scope;
import org.springframework.stereotype.Component;

@Component
public class PriorityHuntFirewall {
  private static final int SCOPE_BATCH = 8;
  private final HuntStorage storage;

  /** Scanned counts native ASUS kernel DROP records inspected, including non-TCP records. */
  public record Snapshot(List<PriorityHunt.Match> matches, boolean limited, Instant lastObservationAt,
                         long scanned, Map<String, Instant> sources) {
    public Snapshot {
      matches = List.copyOf(matches);
      sources = Map.copyOf(sources);
    }
    public Snapshot(List<PriorityHunt.Match> matches, boolean limited, Instant lastObservationAt, long scanned) {
      this(matches, limited, lastObservationAt, scanned, Map.of());
    }
  }

  public PriorityHuntFirewall(HuntStorage storage) { this.storage = storage; }

  public Snapshot inspect(Instant from, Instant until, Instant asOf, List<Asset> assets,
                          List<PriorityHunt.Binding> bindings) {
    return inspect(from, until, asOf, assets, bindings, null);
  }

  /** Crossings in [from,until) plus their five-minute prehistory and thirty-minute follow-up.
   * A SYSLOG recheck selects the original observer; corroboration still spans the authenticated inputs. */
  public Snapshot inspect(Instant from, Instant until, Instant asOf, List<Asset> assets,
                          List<PriorityHunt.Binding> bindings, String source) {
    if (from == null || until == null || asOf == null || !from.isBefore(until)
        || Duration.between(from, until).compareTo(Duration.ofDays(31)) > 0)
      throw new IllegalArgumentException("조회 기간은 31일 이내여야 합니다.");
    var selected = FirewallHuntSql.SourceFilter.of(source);
    var sql = new FirewallHuntSql(storage, asOf);
    var coverage = sql.coverage(from, until, selected);
    if (coverage.lastDrop() == null)
      return new Snapshot(List.of(), coverage.limited(), null, 0, coverage.sources());
    var scopes = sql.scopes(from, until, selected);
    var matches = new ArrayList<PriorityHunt.Match>();
    boolean limited = coverage.limited() || scopes.size() > FirewallHuntSql.MAX_SCOPES;
    int scopeCount = Math.min(scopes.size(), FirewallHuntSql.MAX_SCOPES);
    var context = from.minusSeconds(FirewallAccessDetector.BURST_SECONDS);
    for (int i = 0; i < scopeCount; i += SCOPE_BATCH) {
      var batch = scopes.subList(i, Math.min(i + SCOPE_BATCH, scopeCount));
      var blocks = new LinkedHashMap<Scope, List<Event>>();
      for (var packet : sql.blocks(batch, context, until)) {
        var key = new Scope(packet.sensor(), packet.src(), packet.dst());
        blocks.computeIfAbsent(key, ignored -> new ArrayList<>()).add(packet);
      }
      limited |= blocks.values().stream().anyMatch(rows -> rows.size() > FirewallHuntSql.BLOCK_LIMIT);
      blocks.entrySet().removeIf(group -> group.getValue().size() > FirewallHuntSql.BLOCK_LIMIT
          || !FirewallAccessDetector.qualifies(group.getValue(), from, until, asOf));
      if (blocks.isEmpty()) continue;
      var follow = sql.follow(List.copyOf(blocks.keySet()), context, until.plusSeconds(FirewallAccessDetector.FOLLOW_SECONDS));
      var counts = new HashMap<FollowKey, Integer>();
      follow.forEach(event -> counts.merge(FollowKey.of(event), 1, Integer::sum));
      var clipped = counts.keySet().stream().filter(key -> counts.get(key) > FirewallHuntSql.FOLLOW_LIMIT).toList();
      limited |= !clipped.isEmpty();
      for (var group : blocks.entrySet()) {
        Scope scope = group.getKey();
        boolean partial = clipped.stream().anyMatch(key -> key.src.equals(scope.src())
            && (key.dst.isEmpty() || key.dst.equals(scope.dst())));
        matches.addAll(FirewallAccessDetector.detect(scope, group.getValue(), follow, from, until, asOf,
            assets, bindings, partial));
      }
    }
    matches.sort(Comparator.comparing(PriorityHunt.Match::lastSeenAt).reversed().thenComparing(PriorityHunt.Match::groupKey));
    return new Snapshot(matches, limited, coverage.lastDrop(), coverage.scanned(), coverage.sources());
  }

  private record FollowKey(String src, String dst, Role role) {
    static FollowKey of(Event e) {
      boolean remoteOnly = e.role() == Role.LOGIN || e.role() == Role.HOST;
      return new FollowKey(e.src(), remoteOnly ? "" : e.dst(), e.role());
    }
  }

  public PriorityHuntTelemetry.LateWindow late(Instant receivedAfter, Instant asOf, Instant liveFrom) {
    if (receivedAfter == null || asOf == null || liveFrom == null || liveFrom.isAfter(asOf))
      throw new IllegalArgumentException("잘못된 지연 수집 조회 구간입니다.");
    Instant floor = asOf.minus(Duration.ofDays(30));
    if (!receivedAfter.isBefore(asOf) || !floor.isBefore(liveFrom)) return null;
    return new FirewallHuntSql(storage, asOf).late(receivedAfter, floor, liveFrom);
  }
}
