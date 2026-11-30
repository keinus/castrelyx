package org.castrelyx.manager.hunt.v2;

import java.time.Instant;
import java.util.*;
import org.castrelyx.manager.asset.Asset;

final class FirewallAccessDetector {
  enum Role { BLOCK, PROBE, CONNECTION, HOST, LOGIN }
  record Scope(String sensor, String src, String dst) {}
  record Event(String id, Instant at, String source, String sensor, String kind,
               Role role, String src, String dst, int sport, int dport, String wireId, String asset, boolean nat) {}

  static List<PriorityHunt.Match> detect(Scope scope, List<Event> blocks, List<Event> follow,
      Instant from, Instant until, Instant asOf, List<Asset> assets, List<PriorityHunt.Binding> bindings, boolean limited) {
    var receipts = distinct(follow);
    var inventory = new HashMap<String,Asset>();
    assets.forEach(asset -> inventory.put(asset.assetUid(),asset));
    var byAgent = new HashMap<String,List<PriorityHunt.Binding>>();
    bindings.forEach(b -> byAgent.computeIfAbsent(b.sourceId(), ignored -> new ArrayList<>()).add(b));
    var result = new ArrayList<PriorityHunt.Match>();
    for (Burst burst : bursts(distinct(blocks),until,asOf)) {
      if (!burst.last.isBefore(from)) result.add(match(scope,burst,receipts,asOf,inventory,byAgent,limited));
    }
    return List.copyOf(result);
  }

  static final int PORTS = 10;
  static boolean qualifies(List<Event> events,Instant from,Instant until,Instant asOf) {
    return bursts(distinct(events),until,asOf).stream().anyMatch(b -> !b.last.isBefore(from));
  }

  static final long BURST_SECONDS = 300, FOLLOW_SECONDS = 1800;
  private static final Comparator<Event> ORDER = Comparator.comparing(Event::at).thenComparing(Event::source)
      .thenComparing(Event::sensor).thenComparing(Event::id);

  private static List<Event> distinct(List<Event> events) {
    var ids = new HashSet<List<String>>();
    var nativeIds = new HashSet<List<String>>();
    var packets = new HashSet<List<?>>();
    return events.stream().sorted(ORDER).filter(e -> ids.add(List.of(e.source,e.sensor,e.id)))
        .filter(e -> e.wireId.isEmpty() || nativeIds.add(List.of(e.source,e.sensor,family(e),e.wireId)))
        .filter(e -> packets.add(List.of(e.source,e.sensor,e.role,e.at,e.src,e.sport,e.dst,e.dport))).toList();
  }

  private static final class Burst {
    final Event threshold;
    final List<Event> blocks;
    Instant last;

    Burst(Deque<Event> window, Event threshold) {
      this.threshold = threshold;
      blocks = new ArrayList<>(window);
      last = threshold.at;
    }
  }

  /** Windows overlap clock boundaries and include a packet exactly five minutes before the crossing. */
  private static List<Burst> bursts(List<Event> blocks, Instant until, Instant asOf) {
    var bursts = new ArrayList<Burst>();
    var window = new ArrayDeque<Event>();
    var ports = new HashMap<Integer,Integer>();
    Burst active = null;
    for (Event e : blocks) {
      if (!e.at.isBefore(until) || e.at.isAfter(asOf)) break;
      advance(window,ports,e);
      if (ports.size() < PORTS) continue;
      if (active == null || window.getFirst().at.isAfter(active.last)
          || e.at.isAfter(active.threshold.at.plusSeconds(FOLLOW_SECONDS))) {
        active = new Burst(window,e);
        bursts.add(active);
      } else {
        // A sparse gap may precede this crossing. Retain every packet in the qualifying window.
        Instant previous = active.last;
        if (!previous.equals(e.at)) {
          for (var row : window) if (row.at.isAfter(previous)) active.blocks.add(row);
        } else active.blocks.add(e);
        active.last = e.at;
      }
    }
    return bursts;
  }

  private static void advance(Deque<Event> window, Map<Integer,Integer> ports, Event next) {
    Instant floor = next.at.minusSeconds(BURST_SECONDS);
    while (!window.isEmpty() && window.getFirst().at.isBefore(floor)) {
      int old = window.removeFirst().dport;
      ports.compute(old,(k,n) -> n == 1 ? null : n-1);
    }
    window.addLast(next);
    ports.merge(next.dport,1,Integer::sum);
  }

  private record Socket(String src,int sport,String dst,int dport,Instant at) {
    static Socket of(Event e) { return new Socket(e.src,e.sport,e.dst,e.dport,e.at); }
  }
  private record Chain(Event wire, Event host, Event login, Asset asset) {}
  private record Links(Chain first, boolean ambiguous, List<String> candidates, List<Event> conflicts) {}
  private record Proof(List<Event> packets, List<Event> probes) {}

  private static PriorityHunt.Match match(Scope scope, Burst b, List<Event> follow, Instant asOf,
      Map<String,Asset> inventory, Map<String,List<PriorityHunt.Binding>> bindings, boolean limited) {
    Instant threshold = b.threshold.at, deadline = threshold.plusSeconds(FOLLOW_SECONDS);
    Instant first = b.blocks.getFirst().at;
    var ports = new HashSet<Integer>();
    b.blocks.forEach(e -> ports.add(e.dport));
    var inPeriod = follow.stream().filter(e -> !e.at.isBefore(first) && !e.at.isAfter(asOf)
        && !e.at.isAfter(deadline) && e.src.equals(scope.src)).toList();
    var related = inPeriod.stream().filter(e -> (e.role==Role.LOGIN && (e.dst.isEmpty() || e.dst.equals(scope.dst))
                || e.dst.equals(scope.dst) && ports.contains(e.dport))
            && (e.role==Role.PROBE || !e.at.isBefore(threshold))).toList();
    var proof = witness(related,b.blocks);
    var receivers = inPeriod.stream().filter(e -> e.role == Role.HOST).toList();
    var links = linkedLogins(related,receivers,inventory,bindings);
    boolean nat = links.ambiguous || related.stream().anyMatch(Event::nat);
    boolean confirmed = !limited && !nat && links.first!=null;
    boolean p2 = !limited && !nat && (confirmed || proof!=null);
    var evidence = new ArrayList<PriorityHunt.Evidence>();
    var reasons = new ArrayList<String>();
    var gaps = new ArrayList<String>();
    var packets = new LinkedHashSet<>(portSamples(b.blocks));
    if (proof!=null) packets.addAll(proof.packets);
    packets.forEach(e -> evidence.add(evidence(e,"CONTEXT","인증되지 않은 UDP Syslog · 차단")));
    var anchor = b.threshold;
    evidence.add(new PriorityHunt.Evidence(anchor.id,anchor.sensor,"firewall.threshold",threshold,
        "서로 다른 10번째 TCP 목적지 포트 차단 · 30분 후속 조회 시작","DERIVED",origin(anchor)));
    reasons.add("같은 수집원·출발지·목적지에서 5분 안에 TCP 포트 10개 이상이 차단됐습니다. 이 관측 구간의 서로 다른 목적지 포트는 "
        + ports.size() + "개입니다.");
    if (!limited && proof!=null) {
      proof.probes.forEach(e -> evidence.add(evidence(e,"DIRECT","인증된 "+e.source+" · 같은 포트 접근 관측")));
      reasons.add("인증된 센서 "+proof.probes.getFirst().sensor+" 한 곳에서 같은 TCP 목적지 포트 10개 이상에 대한 접근을 5분 안에 확인했습니다.");
    }
    var connection = related.stream().filter(e -> e.role==Role.CONNECTION || e.role==Role.HOST).findFirst();
    if (confirmed) {
      var chain = links.first;
      if (chain.wire!=null) evidence.add(evidence(chain.wire,"DIRECT","인증된 센서 · TCP 연결 성립"));
      if (chain.host!=null) evidence.add(evidence(chain.host,"DIRECT","대상 Agent · 수신 TCP 소켓"));
      evidence.add(evidence(chain.login,"DIRECT","대상 Agent · 동일 원격 소켓의 인증 성공"));
      reasons.add("같은 방향·서비스로 성립한 연결과 대상 호스트의 인증 성공을 원격 포트 및 사건 시점의 Agent 귀속으로 대조했습니다.");
    } else {
      connection.ifPresent(e -> evidence.add(evidence(e,"CONTEXT","인증된 "+e.source+" · 같은 방향·서비스의 연결 성립")));
      if (connection.isPresent()) reasons.add("같은 방향과 서비스로 성립한 TCP 연결을 후속 관측했습니다.");
      if (!p2) gaps.add("해당 연결과 당시 대상 자산의 인증 성공을 직접 이어 주는 Agent 근거가 부족합니다.");
    }
    if (nat) {
      gaps.add("NAT 주소 대응, 소켓 재사용 또는 Agent 귀속이 모호하여 대상 연결을 확정할 수 없습니다.");
      var conflicts = new LinkedHashSet<>(links.conflicts);
      related.stream().filter(Event::nat).findFirst().ifPresent(conflicts::add);
      conflicts.stream().limit(4).filter(e -> evidence.stream().noneMatch(item ->
          item.id().equals(e.id) && item.source().equals(e.sensor)))
          .forEach(e -> evidence.add(evidence(e,"CONTEXT","주소·소켓 대응을 확정할 수 없는 관측")));
    }
    if (limited) gaps.add("후속 조회 행 한도에 도달해 전체 연결과 귀속을 대조하지 못했습니다.");
    if (proof==null && !confirmed) gaps.add("인증된 단일 센서의 같은 5분 다중 포트 접근 근거가 없습니다.");
    reasons.add("인증된 Router·Agent 30분 후속 조회 구간 · "+threshold+" ~ "+deadline);
    if (!asOf.isBefore(deadline)) {
      reasons.add("30분 후속 관측 구간이 종료됐습니다.");
      if (!p2) gaps.add("후속 관측 종료 시점까지 대조한 기록에서 승격에 필요한 추가 근거를 확인하지 못했습니다.");
    }
    var asset = confirmed ? links.first.asset : null;
    var flowIds = b.blocks.stream().map(e -> HuntWorkspace.hash("firewall-block\0"+e.sensor+"\0"+
        (e.wireId.isEmpty() ? e.id : e.wireId))).distinct().toList();
    evidence.sort(Comparator.comparing(PriorityHunt.Evidence::at).thenComparing(PriorityHunt.Evidence::source)
        .thenComparing(PriorityHunt.Evidence::id).thenComparing(PriorityHunt.Evidence::kind));
    Instant last = evidence.stream().map(PriorityHunt.Evidence::at).max(Comparator.naturalOrder()).orElse(b.last);
    if (last.isBefore(b.last)) last = b.last;
    return new PriorityHunt.Match(HuntWorkspace.hash(String.join("\0","firewall-access-v1",scope.sensor,scope.src,scope.dst)),
        confirmed ? "차단 후 같은 연결에서 대상 호스트 인증 성공" : p2 ? "인증된 센서가 확인한 다중 포트 접근" : "방화벽의 다중 포트 차단",
        asset==null ? null : asset.assetUid(),asset==null ? null : asset.name(),scope.src,scope.dst,scope.sensor,
        p2 ? "P2" : "P3",p2 ? "MEDIUM" : "LOW",first,last,flowIds.size(),reasons,gaps,evidence,
        flowIds,"FIREWALL_ACCESS","ip",scope.dst,nat ? "AMBIGUOUS" : confirmed ? "CONFIRMED" : "UNKNOWN",
        confirmed ? List.of() : links.candidates);
  }

  /** Both the unauthenticated and authenticated sensor must independently see ten common ports in five minutes. */
  private static Proof witness(List<Event> related,List<Event> blocks) {
    var sensors = new LinkedHashMap<List<String>,List<Event>>();
    for (var e : related) if (e.role==Role.PROBE && !e.nat)
      sensors.computeIfAbsent(List.of(e.source,e.sensor,family(e)),ignored -> new ArrayList<>()).add(e);
    for (var observations : sensors.values()) {
      var window = new ArrayDeque<Event>();
      var ports = new HashMap<Integer,Integer>();
      for (var e : observations) {
        advance(window,ports,e);
        if (ports.size()<PORTS) continue;
        var original = new ArrayDeque<Event>();
        var common = new HashMap<Integer,Integer>();
        for (var block : blocks) if (ports.containsKey(block.dport)) {
          advance(original,common,block);
          if (common.size()>=PORTS) {
            var members = new LinkedHashMap<Integer,Event>();
            for (var probe : window) if (common.containsKey(probe.dport)) members.putIfAbsent(probe.dport,probe);
            return new Proof(portSamples(original),members.values().stream().limit(PORTS).toList());
          }
        }
      }
    }
    return null;
  }

  private static List<Event> portSamples(Collection<Event> events) {
    var ports = new LinkedHashSet<Integer>();
    return events.stream().filter(event -> ports.add(event.dport)).limit(PORTS).toList();
  }

  private static Links linkedLogins(List<Event> related, List<Event> receivers, Map<String,Asset> inventory,
      Map<String,List<PriorityHunt.Binding>> bindings) {
    var hosts = new ArrayList<Event>();
    var wires = new ArrayList<Event>();
    var logins = new ArrayList<Event>();
    var owners = new TreeSet<String>();
    var conflicts = new LinkedHashSet<Event>();
    boolean ambiguous = false;
    for (var e : related) {
      if (e.role==Role.CONNECTION) wires.add(e);
      if (e.role!=Role.HOST && e.role!=Role.LOGIN) continue;
      var bound = new TreeSet<String>();
      for (var binding : bindings.getOrDefault(e.sensor,List.of())) if (binding.applies(e.at)) bound.add(binding.assetUid());
      boolean ownershipConflict = bound.size() > 1 || !bound.isEmpty() && !bound.contains(e.asset);
      if (ownershipConflict && (e.role == Role.HOST || related.stream().anyMatch(parent -> socketFits(parent,e)
          && (parent.role == Role.HOST && parent.sensor.equals(e.sensor)
              || parent.role == Role.CONNECTION && !e.dst.isEmpty() && e.dport > 0)))) {
        ambiguous = true;
        conflicts.add(e);
        owners.addAll(bound);
      }
      if (bound.size()!=1 || !bound.contains(e.asset) || !inventory.containsKey(e.asset)) continue;
      if (e.role==Role.HOST) hosts.add(e); else logins.add(e);
    }
    Chain first = null;
    for (var login : logins) {
      var local = hosts.stream().filter(h -> h.sensor.equals(login.sensor) && h.asset.equals(login.asset)
          && socketFits(h,login)).toList();
      Event host = local.isEmpty() ? null : local.getFirst();
      if (host != null) {
        var alternatives = receivers.stream().filter(candidate -> candidate.sensor.equals(login.sensor)
            && candidate.asset.equals(login.asset) && socketFits(candidate,login)).toList();
        if (alternatives.size() > 1) {
          ambiguous = true;
          conflicts.addAll(alternatives);
          continue;
        }
      }
      // A native logon commonly supplies only the remote socket. Require the bound receiving
      // Agent's inbound event to supply its local address and service in that case.
      if (host==null && (login.dst.isEmpty() || login.dport<=0)) continue;
      // A shared address on two contemporaneous receiving assets cannot identify one host,
      // even when only one of the two Agents has an available authentication record.
      for (var candidate : hosts) if (socketFits(candidate,login)
          && (host==null || candidate.dport==host.dport
              && Math.abs(candidate.at.toEpochMilli()-host.at.toEpochMilli())<=5000)) owners.add(candidate.asset);
      var candidates = new LinkedHashMap<Socket,Event>();
      for (var wire : wires) if (socketFits(wire,login) && (host==null || wire.dport==host.dport
          && Math.abs(wire.at.toEpochMilli()-host.at.toEpochMilli())<=5000))
        candidates.putIfAbsent(Socket.of(wire),wire);
      if (candidates.size()>1) { ambiguous = true; conflicts.addAll(candidates.values()); continue; }
      var wire = candidates.isEmpty() ? null : candidates.values().iterator().next();
      if (wire==null && host==null) continue;
      owners.add(login.asset);
      if (first==null) first = new Chain(wire,host,login,inventory.get(login.asset));
    }
    return new Links(first,ambiguous || owners.size()>1,List.copyOf(owners),List.copyOf(conflicts));
  }

  private static boolean socketFits(Event connection, Event login) {
    return !connection.at.isAfter(login.at) && connection.sport>0 && connection.sport==login.sport
        && connection.src.equals(login.src) && (login.dst.isEmpty() || login.dst.equals(connection.dst))
        && (login.dport==0 || login.dport==connection.dport);
  }

  private static PriorityHunt.Evidence evidence(Event e,String relation,String summary) {
    String socket = e.role==Role.LOGIN ? " · 원격 "+e.src+" ["+e.sport+"]" :
        " · TCP "+e.src+" → "+e.dst+" ["+e.dport+"]";
    return new PriorityHunt.Evidence(e.id,e.sensor,e.kind,e.at,summary+socket,relation,origin(e));
  }

  private static String origin(Event e) { return PriorityHuntCorrelator.eventOrigin(e.sensor,e.id,e.at); }

  private static String family(Event event) {
    int separator = event.kind.indexOf('.');
    return separator < 0 ? event.kind : event.kind.substring(0,separator);
  }

  private FirewallAccessDetector() {}
}
