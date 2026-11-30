package org.castrelyx.manager.hunt.v2;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.apache.hc.core5.net.InetAddressUtils;
import org.castrelyx.manager.asset.Asset;

/** Event-time correlation of active IP intelligence, periodic Zeek traffic and endpoint observations. */
public final class PriorityHuntCorrelator {
  private PriorityHuntCorrelator() {}

  public static final String ATTRIBUTION_CONFLICT = "동일 연결에 대응하는 자산 또는 연결 후보가 여러 개입니다.";
  private static final long WINDOW_MS = Duration.ofMinutes(30).toMillis();
  private static final int MIN_FLOWS = 20;
  private static final int JOIN_SECONDS = 5;

  record Tuple(String src, int sport, String dst, int dport, String protocol) {}
  record Group(String observer, String src, String dst, int dport, String protocol) {
    String digest() {
      return hash("priority-ip-v1", observer, src, dst, Integer.toString(dport), protocol);
    }
  }
  record Observation(Instant at, String id, String sensor, Tuple tuple, Map<String, Object> row) {
    Group group() {
      return new Group(sensor, tuple.src, tuple.dst, tuple.dport, tuple.protocol);
    }

    String flowId() {
      // Independent capture UIDs can be assigned to mirrors of the same start and five-tuple.
      return hash("zeek.conn", sensor, tuple.src, Integer.toString(tuple.sport),
          tuple.dst, Integer.toString(tuple.dport), tuple.protocol, at.toString());
    }
  }

  private static final Comparator<Observation> ORDER = Comparator.comparing(Observation::at)
      .thenComparing(Observation::sensor).thenComparing(Observation::id);
  private static final Comparator<PriorityHunt.Indicator> INDICATOR_ORDER =
      Comparator.comparingInt(PriorityHunt.Indicator::confidence).reversed()
          .thenComparing(PriorityHunt.Indicator::id);

  public static List<PriorityHunt.Match> correlate(List<Map<String, Object>> rows,
      List<PriorityHunt.Indicator> indicators, List<Asset> assets, List<PriorityHunt.Binding> bindings, Instant asOf) {
    var active = new HashMap<String, List<PriorityHunt.Indicator>>();
    for (var ioc : indicators) {
      var ip = address(ioc.value());
      if (ip == null || !external(ip) || ioc.id() == null || ioc.learnedAt() == null
          || ioc.learnedAt().isAfter(asOf) || !valid(ioc, asOf)) continue;
      active.computeIfAbsent(ip.getHostAddress(), ignored -> new ArrayList<>()).add(ioc);
    }
    if (active.isEmpty()) return List.of();
    active.values().forEach(values -> values.sort(INDICATOR_ORDER));

    var routers = new ArrayList<Observation>();
    var agents = new ArrayList<Observation>();
    for (var row : rows) {
      boolean zeek = "SECURITY_ROUTER".equals(row.get("source_type")) && "zeek.conn".equals(row.get("event_type"));
      boolean agent = "AGENT".equals(row.get("source_type")) && "process.network".equals(row.get("event_type"));
      if (!zeek && !agent) continue;
      var dst = address(value(row, "dst_ip"));
      if (dst == null || !active.containsKey(dst.getHostAddress())) continue;
      var event = observation(row, dst, asOf, zeek);
      if (event == null) continue;
      if (zeek && active.get(event.tuple.dst).stream().anyMatch(ioc -> valid(ioc, event.at))) routers.add(event);
      if (agent && processSend(row, false) && (!value(row, "process_id").isEmpty() || !basename(row).isEmpty()))
        agents.add(event);
    }

    var groups = new LinkedHashMap<Group, List<Observation>>();
    var byTuple = new HashMap<Tuple, List<Observation>>();
    for (var flow : uniqueRouters(routers, ORDER)) {
      groups.computeIfAbsent(flow.group(), ignored -> new ArrayList<>()).add(flow);
      byTuple.computeIfAbsent(flow.tuple, ignored -> new ArrayList<>()).add(flow);
    }
    var inventory = new HashMap<String, Asset>();
    for (var asset : assets) if (asset.assetUid() != null && !asset.assetUid().isBlank())
      inventory.put(asset.assetUid(), asset);
    var bindingsBySource = new HashMap<String, List<PriorityHunt.Binding>>();
    for (var binding : bindings)
      bindingsBySource.computeIfAbsent(binding.sourceId(), ignored -> new ArrayList<>()).add(binding);
    var joins = join(agents, byTuple);
    var matches = new ArrayList<PriorityHunt.Match>();
    for (var entry : groups.entrySet()) {
      var group = entry.getKey();
      for (var episode : episodes(entry.getValue()))
        matches.add(match(group, episode, active.get(group.dst), inventory, bindingsBySource, joins));
    }
    matches.sort(Comparator.comparing(PriorityHunt.Match::lastSeenAt).reversed()
        .thenComparing(PriorityHunt.Match::groupKey));
    return List.copyOf(matches);
  }

  static Observation observation(Map<String,Object> row, InetAddress dst, Instant asOf, boolean wire) {
    var src = address(value(row, "src_ip"));
    Instant at = instant(value(row, "at"));
    String id = value(row, "id"), sensor = value(row, "source_id");
    int sport = port(row.get("src_port")), dport = port(row.get("dst_port"));
    String proto = value(row, "protocol").toLowerCase(Locale.ROOT);
    if (src == null || at == null || at.isAfter(asOf) || id.isEmpty() || sensor.isEmpty()
        || sport == 0 || dport == 0 || !(proto.equals("tcp") || proto.equals("udp"))) return null;
    if (wire && (!outbound(row, src) || !established(row))) return null;
    return new Observation(at, id, sensor, new Tuple(src.getHostAddress(), sport, dst.getHostAddress(), dport, proto), row);
  }

  static List<Observation> uniqueRouters(List<Observation> routers, Comparator<Observation> order) {
    routers.sort(order);
    var ids = new HashSet<String>();
    var connectionIds = new HashSet<String>();
    var flowIds = new HashSet<String>();
    var distinct = new ArrayList<Observation>();
    for (var flow : routers) {
      String uid = value(flow.row, "connection_uid");
      if (!ids.add(flow.sensor + "\0" + flow.id)) continue;
      if (!uid.isEmpty() && !connectionIds.add(flow.sensor + "\0" + uid)) continue;
      if (flowIds.add(flow.flowId())) distinct.add(flow);
    }
    return distinct;
  }

  private static boolean valid(PriorityHunt.Indicator ioc, Instant at) {
    return (ioc.validFrom() == null || !at.isBefore(ioc.validFrom()))
        && (ioc.expiresAt() == null || at.isBefore(ioc.expiresAt()));
  }

  /** A process event must identify exactly one wire observation across all candidate sensors. */
  private record Joins(Map<Observation, List<Observation>> endpoints, Set<Observation> ambiguous) {}

  private static Joins join(List<Observation> agents, Map<Tuple, List<Observation>> byTuple) {
    var endpoints = new HashMap<Observation, List<Observation>>();
    var ambiguous = new HashSet<Observation>();
    agents.sort(ORDER);
    var seen = new HashSet<String>();
    for (var agent : agents) {
      if (!seen.add(agent.sensor + "\0" + value(agent.row, "observed_asset_uid") + "\0" + agent.id)) continue;
      var flows = byTuple.get(agent.tuple);
      if (flows == null) continue;
      Instant from = agent.at.minusSeconds(JOIN_SECONDS), until = agent.at.plusSeconds(JOIN_SECONDS);
      int lo = lowerBound(flows, from), hi = lo;
      while (hi < flows.size() && !flows.get(hi).at.isAfter(until)) hi++;
      if (hi == lo + 1) endpoints.computeIfAbsent(flows.get(lo), ignored -> new ArrayList<>()).add(agent);
      else if (hi > lo + 1) ambiguous.addAll(flows.subList(lo, hi));
    }
    return new Joins(endpoints, ambiguous);
  }

  private static int lowerBound(List<Observation> flows, Instant target) {
    int low = 0, high = flows.size();
    while (low < high) {
      int mid = (low + high) >>> 1;
      if (flows.get(mid).at.isBefore(target)) low = mid + 1;
      else high = mid;
    }
    return low;
  }

  /** D01's rolling 30 minute population CV and median positive interval. */
  private static final class Gaps {
    private final TreeMap<Long, Integer> counts = new TreeMap<>();
    private int count;
    private long sum, squares;

    void change(long gap, int change) {
      if (gap <= 0 || gap > WINDOW_MS) return;
      counts.compute(gap, (key, previous) -> {
        int updated = (previous == null ? 0 : previous) + change;
        return updated == 0 ? null : updated;
      });
      count += change;
      sum += change * gap;
      squares += change * gap * gap;
    }

    boolean periodic() {
      if (count < MIN_FLOWS - 1) return false;
      // CV <= .2 iff E[x²] <= 1.04 E[x]².
      if ((double) squares * count > 1.04 * sum * sum) return false;
      int lower = (count - 1) / 2, upper = count / 2, scanned = 0;
      long first = 0;
      for (var entry : counts.entrySet()) {
        int next = scanned + entry.getValue();
        if (scanned <= lower && lower < next) first = entry.getKey();
        if (upper < next) {
          long twiceMedian = first + entry.getKey();
          return twiceMedian >= 20_000 && twiceMedian <= 600_000;
        }
        scanned = next;
      }
      return false;
    }
  }

  private static long elapsed(Observation earlier, Observation later) {
    return later.at.toEpochMilli() - earlier.at.toEpochMilli();
  }

  static List<List<Observation>> episodes(List<Observation> flows) {
    var result = new ArrayList<List<Observation>>();
    var gaps = new Gaps();
    int left = 0, begin = -1, end = -1;
    for (int right = 0; right < flows.size(); right++) {
      if (right > 0) gaps.change(elapsed(flows.get(right - 1), flows.get(right)), 1);
      while (elapsed(flows.get(left), flows.get(right)) > WINDOW_MS) {
        gaps.change(elapsed(flows.get(left), flows.get(left + 1)), -1);
        left++;
      }
      if (right - left + 1 < MIN_FLOWS || !gaps.periodic()) continue;
      if (begin < 0 || left > end) {
        if (begin >= 0) result.add(flows.subList(begin, end + 1));
        begin = left;
      }
      end = right;
    }
    if (begin >= 0) result.add(flows.subList(begin, end + 1));
    return result;
  }

  private static PriorityHunt.Match match(Group group, List<Observation> episode,
      List<PriorityHunt.Indicator> indicators, Map<String, Asset> inventory,
      Map<String, List<PriorityHunt.Binding>> bindings, Joins joins) {
    var first = episode.getFirst();
    var last = episode.getLast();
    // An IOC active at the first event and asOf covers the entire included episode.
    var ioc = indicators.stream().filter(i -> valid(i, first.at)).findFirst().orElseThrow();
    var reasons = new ArrayList<String>();
    reasons.add("탐지 평가 시점에 유효했던 위협 지표와 목적지 IP가 일치했습니다.");
    reasons.add("30분 이동 구간에서 20건 이상의 외부 연결이 반복됐습니다. 중앙 간격은 10~300초이고 간격 변동계수는 0.2 이하입니다.");
    if (first.at.isBefore(ioc.learnedAt())) reasons.add("지표 수집 전에 발생한 통신을 소급 대조했습니다.");
    var gaps = new ArrayList<String>();
    var evidence = new ArrayList<PriorityHunt.Evidence>();
    evidence.add(new PriorityHunt.Evidence(ioc.id(), ioc.source(), "indicator.ip", ioc.learnedAt(),
        group.dst + " · 지표 신뢰도 " + ioc.confidence() + " · 유효 시작 "
            + (ioc.validFrom() == null ? "미지정" : ioc.validFrom()) + " · 만료 "
            + (ioc.expiresAt() == null ? "미지정" : ioc.expiresAt())));
    evidence.add(wireEvidence(first));
    evidence.add(wireEvidence(last));

    var assetUids = new HashSet<String>();
    boolean conflict = false;
    boolean unverifiedBinding = false;
    int corroborated = 0;
    Observation representative = null, correspondingFlow = null;
    for (var flow : episode) {
      conflict |= joins.ambiguous.contains(flow);
      var processes = new HashSet<String>();
      boolean verifiedFlow = false;
      for (var endpoint : joins.endpoints.getOrDefault(flow, List.of())) {
        String uid = value(endpoint.row, "observed_asset_uid");
        assetUids.add(uid);
        processes.add(uid + "\0" + endpoint.sensor + "\0" + value(endpoint.row, "process_id") + "\0" + basename(endpoint.row));
        var candidates = bindings.getOrDefault(endpoint.sensor, List.of()).stream()
            .filter(binding -> binding.applies(endpoint.at))
            .toList();
        if (candidates.isEmpty()) {
          unverifiedBinding = true;
          continue;
        }
        if (candidates.stream().anyMatch(binding -> !uid.equals(binding.assetUid()))) {
          conflict = true;
          continue;
        }
        verifiedFlow = true;
        if (representative == null) {
          representative = endpoint;
          correspondingFlow = flow;
        }
      }
      if (verifiedFlow) corroborated++;
      conflict |= processes.size() > 1;
    }
    conflict |= assetUids.size() > 1;
    Asset asset = !conflict && representative != null ? inventory.get(value(representative.row, "observed_asset_uid")) : null;
    if (unverifiedBinding) gaps.add("관측 당시 일부 Agent 수집원과 자산의 바인딩을 확인할 수 없었습니다.");
    if (asset == null) gaps.add(conflict ? ATTRIBUTION_CONFLICT : "등록 자산의 Agent 프로세스와 연결을 대조할 근거가 부족합니다.");
    else {
      reasons.add("관측 시점에 자산에 연결된 Agent가 동일한 출발지·목적지 IP, 양쪽 포트, 프로토콜을 5초 이내에 기록했습니다.");
      if (corroborated < episode.size())
        gaps.add("이 탐지 구간에서 프로세스를 직접 확인한 연결은 " + corroborated + "/" + episode.size() + "건입니다.");
      if (correspondingFlow != first && correspondingFlow != last) evidence.add(wireEvidence(correspondingFlow));
      String name = basename(representative.row);
      evidence.add(new PriorityHunt.Evidence(representative.id, representative.sensor, "process.network",
          representative.at, (name.isEmpty() ? "프로세스" : name) + " · " + describe(representative.tuple),
          "DIRECT", eventOrigin(representative.sensor, representative.id, representative.at)));
    }
    return new PriorityHunt.Match(group.digest(), "위협 지표 IP로 주기적인 외부 연결",
        asset == null ? null : asset.assetUid(), asset == null ? null : asset.name(), group.src, group.dst,
        group.observer, asset == null ? "P2" : "P1", asset == null ? "MEDIUM" : "HIGH", first.at, last.at,
        episode.size(), List.copyOf(reasons), List.copyOf(gaps), List.copyOf(evidence),
        episode.stream().map(Observation::flowId).toList());
  }

  static PriorityHunt.Evidence wireEvidence(Observation event) {
    return new PriorityHunt.Evidence(event.id, event.sensor, "zeek.conn", event.at,
        describe(event.tuple) + " · " + value(event.row, "connection_state"),
        "DIRECT", eventOrigin(event.sensor, event.id, event.at));
  }

  static String eventOrigin(String source, String id, Instant at) {
    return source + ":" + id + ":" + at;
  }

  static String eventFlowId(String sourceType, String kind, String source, String id, Instant at, String assetUid) {
    return hash(sourceType, kind, eventOrigin(source, id, at), assetUid);
  }

  private static String describe(Tuple tuple) {
    return tuple.protocol.toUpperCase(Locale.ROOT) + " " + tuple.src + " [" + tuple.sport + "] → " + tuple.dst + " [" + tuple.dport + "]";
  }

  static String basename(Map<String, Object> row) {
    String path = value(row, "process_name").replace('\\', '/');
    String name = path.substring(path.lastIndexOf('/') + 1);
    return name.matches("[\\p{L}\\p{N}_.-]{1,96}") ? name : "";
  }

  /** A receiver or a rejected socket cannot identify the endpoint that made a successful wire connection. */
  static boolean processSend(Map<String, Object> row, boolean requireInitiator) {
    String direction = value(row,"initiated").toLowerCase(Locale.ROOT);
    if ((requireInitiator || !direction.isEmpty()) && !Set.of("true","1").contains(direction)) return false;
    if (Set.of("failure","failed","denied","blocked","rejected").contains(value(row,"outcome").toLowerCase(Locale.ROOT))) return false;
    String state = value(row,"connection_state").toUpperCase(Locale.ROOT);
    return state.isEmpty() || established(row) || Set.of("ESTABLISHED","CONNECTED").contains(state);
  }

  static boolean established(Map<String, Object> row) {
    // In particular, S0/REJ/RSTOS0 attempts are never established, even when packet bytes exist.
    return switch (value(row, "connection_state").toUpperCase(Locale.ROOT)) {
      case "SF", "S1", "S2", "S3", "RSTO", "RSTR" -> true;
      default -> false;
    };
  }

  static boolean outbound(Map<String, Object> row, InetAddress src) {
    String orig = value(row, "local_orig").toLowerCase(Locale.ROOT);
    String resp = value(row, "local_resp").toLowerCase(Locale.ROOT);
    if (!(resp.isEmpty() || resp.equals("false") || resp.equals("0"))) return false;
    boolean local = orig.equals("true") || orig.equals("1");
    if (!orig.isEmpty() && !local) return false;
    var b = src.getAddress();
    boolean internal = src.isSiteLocalAddress() || b.length == 16 && (b[0] & 0xfe) == 0xfc
        || b.length == 4 && (b[0] & 255) == 100 && (b[1] & 0xc0) == 64;
    return internal || local && external(src);
  }

  static boolean external(InetAddress ip) {
    var b = ip.getAddress();
    int a = b[0] & 255, second = b[1] & 255, third = b[2] & 255;
    if (b.length == 16) {
      // Global unicast, excluding special-purpose, benchmarking, documentation and transition prefixes.
      if ((a & 0xe0) != 0x20) return false;
      if (a == 0x20 && second == 0x01)
        return !(third < 2 || third == 0x0d && (b[3] & 255) == 0xb8);
      return !(a == 0x20 && second == 2 || a == 0x3f && second == 0xff && (third & 0xf0) == 0);
    }
    return !(a == 0 || a == 10 || a == 127 || a >= 224 || a == 100 && (second & 192) == 64
        || a == 169 && second == 254 || a == 172 && second >= 16 && second <= 31
        || a == 192 && (second == 168 || second == 0 && (third == 0 || third == 2) || second == 88 && third == 99)
        || a == 198 && (second == 18 || second == 19 || second == 51 && third == 100)
        || a == 203 && second == 0 && third == 113);
  }

  /** Input is a canonical IPv6 string (including IPv4-mapped literals) or NULL. */
  static String localTrafficSql(String normalized) {
    return "arrayExists(cidr -> isIPAddressInRange(ifNull(" + normalized + ",'::'),cidr),"
        + "['fe80::/10','ff00::/8','::ffff:169.254.0.0/112','::ffff:224.0.0.0/100','::ffff:255.255.255.255/128'])";
  }

  static String publicDestinationSql(String normalized) {
    String ip = "ifNull(" + normalized + ",'::')";
    // Keep non-routable groups out before the per-window candidate limit, including mapped IPv4.
    return "((isIPAddressInRange(" + ip + ",'2000::/3') OR isIPAddressInRange(" + ip + ",'::ffff:0:0/96'))"
        + " AND NOT arrayExists(cidr -> isIPAddressInRange(" + ip + ",cidr),"
        + "['2001::/23','2001:db8::/32','2002::/16','3fff::/20',"
        + "'::ffff:0.0.0.0/104','::ffff:10.0.0.0/104','::ffff:100.64.0.0/106','::ffff:127.0.0.0/104',"
        + "'::ffff:169.254.0.0/112','::ffff:172.16.0.0/108','::ffff:192.0.0.0/120','::ffff:192.0.2.0/120',"
        + "'::ffff:192.88.99.0/120','::ffff:192.168.0.0/112','::ffff:198.18.0.0/111','::ffff:198.51.100.0/120',"
        + "'::ffff:203.0.113.0/120','::ffff:224.0.0.0/99']))";
  }

  static InetAddress address(String literal) {
    if (literal == null || literal.length() > 45 || literal.indexOf('%') >= 0
        || !(InetAddressUtils.isIPv4(literal) || InetAddressUtils.isIPv6(literal)
            || InetAddressUtils.isIPv4MappedIPv6(literal))) return null;
    try {
      return InetAddress.getByName(literal); // validated numeric literals only
    } catch (UnknownHostException e) {
      return null;
    }
  }

  static int port(Object value) {
    if (value == null) return 0;
    try {
      double n = Double.parseDouble(value.toString());
      return n > 0 && n <= 65535 && n == Math.rint(n) ? (int) n : 0;
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  static Instant instant(String value) {
    try {
      return Instant.parse(value);
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  static String value(Map<String, Object> row, String key) {
    return Objects.toString(row.get(key), "").strip();
  }

  private static String hash(String... parts) {
    return HuntWorkspace.hash(String.join("\0", parts));
  }
}
