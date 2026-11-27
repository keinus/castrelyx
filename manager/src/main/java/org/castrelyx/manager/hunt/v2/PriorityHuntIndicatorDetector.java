package org.castrelyx.manager.hunt.v2;

import static org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.address;
import static org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.established;
import static org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.eventFlowId;
import static org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.eventOrigin;
import static org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.external;
import static org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.instant;
import static org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.outbound;
import static org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.port;
import static org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.value;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.castrelyx.manager.asset.Asset;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Binding;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Evidence;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Indicator;
import org.castrelyx.manager.hunt.v2.PriorityHunt.Match;

/** Exact typed IOC observations, with evidence and attribution evaluated at event time. */
final class PriorityHuntIndicatorDetector {
  private static final Duration EPISODE_GAP = Duration.ofMinutes(30);
  private static final int REPRESENTATIVE_LIMIT = 8;
  private static final Pattern HOST_PORT = Pattern.compile("[0-9]{1,5}");
  private static final Comparator<Indicator> INDICATOR_ORDER = Comparator
      .comparingInt(Indicator::confidence).reversed().thenComparing(Indicator::id);

  private PriorityHuntIndicatorDetector() {}

  private record Subject(String type, String value) {}
  private record Event(Instant at, String sourceType, String source, String id, String kind,
                       String observedAsset, Map<String, Object> row) {
    String origin() {
      return eventOrigin(source, id, at);
    }
  }
  private record Observation(Event event, Subject subject, String sourceIp, String destinationIp,
                             boolean endpoint, String description, String periodicKey, String flowId) {}
  private record Selection(List<Indicator> indicators, boolean retrospective, boolean limited, int confidence) {}
  private record Sighting(Observation observation, Selection intel, Asset asset) {}

  static List<Match> correlate(List<Map<String, Object>> rows, List<Indicator> indicators,
      List<Asset> assets, List<Binding> bindings, Instant asOf) {
    Map<Subject, List<Indicator>> active = active(indicators, asOf);
    if (active.isEmpty()) return List.of();
    Map<String, Asset> inventory = new HashMap<>();
    for (Asset asset : assets) {
      if (asset.assetUid() != null && !asset.assetUid().isBlank()) inventory.put(asset.assetUid(), asset);
    }
    Map<String, List<Binding>> bindingsBySource = new HashMap<>();
    for (Binding binding : bindings) {
      bindingsBySource.computeIfAbsent(binding.sourceId(), ignored -> new ArrayList<>()).add(binding);
    }
    List<Observation> observations = rows.stream().map(row -> observation(row, asOf))
        .filter(Objects::nonNull)
        .sorted(Comparator.comparing((Observation o) -> o.event().at())
            .thenComparing(o -> o.event().sourceType()).thenComparing(o -> o.event().source())
            .thenComparing(o -> o.event().id())).toList();
    Map<String, LinkedHashMap<String, Sighting>> groups = new LinkedHashMap<>();
    for (Observation observation : observations) {
      Event event = observation.event();
      Selection intel = select(active.getOrDefault(observation.subject(), List.of()), event.at());
      if (intel.indicators().isEmpty()) continue;
      Asset asset = attributedAsset(observation, inventory, bindingsBySource);
      String group = group(observation);
      groups.computeIfAbsent(group, ignored -> new LinkedHashMap<>())
          .putIfAbsent(observation.flowId(), new Sighting(observation, intel, asset));
    }
    var matches = new ArrayList<Match>();
    groups.forEach((key, group) -> addEpisodes(key, List.copyOf(group.values()), matches));
    matches.sort(Comparator.comparing(Match::lastSeenAt).reversed().thenComparing(Match::groupKey));
    return List.copyOf(matches);
  }

  private static Map<Subject, List<Indicator>> active(List<Indicator> indicators, Instant asOf) {
    Map<Subject, List<Indicator>> active = new HashMap<>();
    for (Indicator ioc : indicators) {
      if (ioc.id() == null || ioc.source() == null || ioc.learnedAt() == null
          || ioc.learnedAt().isAfter(asOf) || !valid(ioc, asOf)) continue;
      String canonical = canonical(ioc.type(), ioc.value());
      if (!canonical.isEmpty()) {
        active.computeIfAbsent(new Subject(ioc.type(), canonical), ignored -> new ArrayList<>()).add(ioc);
      }
    }
    active.values().forEach(matches -> matches.sort(INDICATOR_ORDER));
    return active;
  }

  private static Observation observation(Map<String, Object> row, Instant asOf) {
    String sourceType = value(row, "source_type"), source = value(row, "source_id");
    String id = value(row, "id"), kind = value(row, "event_type");
    Instant at = instant(value(row, "at"));
    if (!(sourceType.equals("AGENT") || sourceType.equals("SECURITY_ROUTER"))
        || source.isEmpty() || id.isEmpty() || at == null || at.isAfter(asOf)) return null;
    var event = new Event(at, sourceType, source, id, kind, value(row, "observed_asset_uid"), row);
    boolean agent = sourceType.equals("AGENT");
    return switch (kind) {
      case "zeek.conn" -> wireIp(event);
      case "process.network" -> agent && PriorityHuntCorrelator.processSend(row, true)
          ? observation(event, "ip", "dst_ip", true, "발신 프로세스 연결의 목적지 IP") : null;
      case "zeek.dns", "suricata.dns" -> observation(event, "domain", "dns_query", false, "패킷의 DNS 질의 이름");
      case "process.dns" -> agent
          ? observation(event, "domain", "dns_query", true, "프로세스의 DNS 질의 이름") : null;
      case "zeek.ssl", "suricata.tls" -> observation(event, "domain", "tls_server_name", false, "TLS 서버 이름(SNI)");
      case "zeek.http", "suricata.http" -> observation(event, "domain", "http_host", false, "HTTP 요청의 Host");
      case "process.start" -> agent
          ? observation(event, "sha256", "observed_sha256", true, "시작한 프로세스 실행 파일의 SHA-256") : null;
      case "file.hash" -> agent
          ? observation(event, "sha256", "observed_sha256", true, "Agent가 기록한 파일의 SHA-256") : null;
      case "zeek.files", "suricata.fileinfo" ->
          observation(event, "sha256", "observed_sha256", false, "네트워크에서 전송된 파일의 SHA-256");
      default -> null;
    };
  }

  private static Observation wireIp(Event event) {
    var row = event.row();
    var src = address(value(row, "src_ip"));
    var dst = address(value(row, "dst_ip"));
    int sport = port(row.get("src_port")), dport = port(row.get("dst_port"));
    String protocol = value(row, "protocol").toLowerCase(Locale.ROOT);
    if (src == null || dst == null || sport == 0 || dport == 0
        || !(protocol.equals("tcp") || protocol.equals("udp")) || !established(row) || !outbound(row, src)) return null;
    String localResponse = value(row, "local_resp");
    if (!external(dst) && !(localResponse.equalsIgnoreCase("false") || localResponse.equals("0"))) return null;
    String sourceIp = src.getHostAddress(), destinationIp = dst.getHostAddress();
    String periodicKey = event.sourceType().equals("SECURITY_ROUTER")
        ? hash("priority-ip-v1", event.source(), sourceIp, destinationIp, Integer.toString(dport), protocol) : null;
    String flow = periodicKey == null ? observationId(event)
        : hash("zeek.conn", event.source(), sourceIp, Integer.toString(sport),
            destinationIp, Integer.toString(dport), protocol, event.at().toString());
    return new Observation(event, new Subject("ip", destinationIp), sourceIp, destinationIp, false,
        "수립된 발신 연결의 목적지 IP", periodicKey, flow);
  }

  private static Observation observation(Event event, String type, String field, boolean endpoint, String description) {
    var row = event.row();
    String text = row.get(field) instanceof String value ? value : "";
    String observed = canonical(type, field.equals("http_host") ? httpHostname(text) : text);
    if (observed.isEmpty()) return null;
    String sourceIp = canonical("ip", value(row, "src_ip"));
    String destinationIp = canonical("ip", value(row, "dst_ip"));
    return new Observation(event, new Subject(type, observed), sourceIp, destinationIp, endpoint, description,
        null, observationId(event));
  }

  private static String observationId(Event event) {
    return eventFlowId(event.sourceType(), event.kind(), event.source(), event.id(), event.at(), event.observedAsset());
  }

  private static String httpHostname(String host) {
    int colon = host.indexOf(':');
    if (colon < 0) return host;
    String port = host.substring(colon + 1);
    return HOST_PORT.matcher(port).matches() && Integer.parseInt(port) <= 65535 ? host.substring(0, colon) : "";
  }

  private static Selection select(List<Indicator> sorted, Instant at) {
    var bySource = new LinkedHashMap<String, Indicator>();
    var more = new ArrayList<Indicator>();
    int count = 0;
    int confidence = 0;
    boolean retrospective = false;
    for (Indicator ioc : sorted) {
      if (at != null && !valid(ioc, at)) continue;
      count++;
      confidence = Math.max(confidence, ioc.confidence());
      retrospective |= at != null && at.isBefore(ioc.learnedAt());
      if (bySource.size() < REPRESENTATIVE_LIMIT && !bySource.containsKey(ioc.source())) bySource.put(ioc.source(), ioc);
      else if (more.size() < REPRESENTATIVE_LIMIT) more.add(ioc);
    }
    var selected = new ArrayList<>(bySource.values());
    for (Indicator ioc : more) {
      if (selected.size() == REPRESENTATIVE_LIMIT) break;
      selected.add(ioc);
    }
    return new Selection(List.copyOf(selected), retrospective, count > REPRESENTATIVE_LIMIT, confidence);
  }

  private static Asset attributedAsset(Observation observation, Map<String, Asset> inventory,
      Map<String, List<Binding>> bindings) {
    var event = observation.event();
    if (!observation.endpoint() || event.observedAsset().isEmpty()) return null;
    var activeAssets = bindings.getOrDefault(event.source(), List.of()).stream()
        .filter(binding -> binding.applies(event.at())).map(Binding::assetUid).distinct().toList();
    return activeAssets.size() == 1 && event.observedAsset().equals(activeAssets.getFirst())
        ? inventory.get(event.observedAsset()) : null;
  }

  private static String group(Observation observation) {
    if (observation.periodicKey() != null) return observation.periodicKey();
    Event event = observation.event();
    String participant = observation.endpoint() ? event.observedAsset() : observation.sourceIp();
    if (participant.isEmpty()) participant = event.origin();
    return hash("priority-ioc-v1", observation.subject().type(), observation.subject().value(),
        event.sourceType(), event.source(), observation.endpoint() ? "endpoint" : "wire", participant);
  }

  private static void addEpisodes(String group, List<Sighting> sightings, List<Match> matches) {
    int start = 0;
    for (int i = 1; i < sightings.size(); i++) {
      Instant previous = sightings.get(i - 1).observation().event().at();
      Instant current = sightings.get(i).observation().event().at();
      if (Duration.between(previous, current).compareTo(EPISODE_GAP) <= 0) continue;
      matches.add(match(group, sightings.subList(start, i)));
      start = i;
    }
    matches.add(match(group, sightings.subList(start, sightings.size())));
  }

  private static Match match(String group, List<Sighting> episode) {
    Sighting first = episode.getFirst(), last = episode.getLast();
    Observation observed = first.observation();
    Subject subject = observed.subject();
    Asset asset = episode.stream().allMatch(s -> s.asset() != null) ? first.asset() : null;
    String title = switch (subject.type()) {
      case "domain" -> "위협 지표 도메인 관측";
      case "sha256" -> "위협 지표 SHA-256 관측";
      default -> "위협 지표 IP 연결 관측";
    };
    var reasons = new ArrayList<String>();
    reasons.add("관측된 구조화 값이 당시 유효했던 위협 지표와 정확히 일치했습니다.");
    if (episode.stream().anyMatch(s -> s.intel().retrospective()))
      reasons.add("지표 수집 전에 발생한 기록을 소급 대조했습니다.");
    if (asset != null) reasons.add("관측 시점의 인증된 Agent 연결에서 자산을 확인했습니다.");
    var explanations = new LinkedHashSet<String>();
    episode.forEach(s -> explanations.add(s.observation().description()));
    reasons.add("관측 유형 " + String.join(", ", explanations));

    var evidence = new ArrayList<Evidence>();
    Selection selected = select(episode.stream().flatMap(s -> s.intel().indicators().stream())
        .distinct().sorted(INDICATOR_ORDER).toList(), null);
    selected.indicators().forEach(ioc -> evidence.add(new Evidence(ioc.id(), ioc.source(),
        "indicator." + subject.type(), ioc.learnedAt(), subject.value() + " · 지표 신뢰도 " + ioc.confidence()
            + " · 유효 시작 " + displayTime(ioc.validFrom()) + " · 만료 " + displayTime(ioc.expiresAt()), "CONTEXT", null)));
    var represented = new LinkedHashSet<Observation>();
    represented.add(observed);
    var kinds = new LinkedHashSet<String>();
    for (Sighting sighting : episode) {
      Observation item = sighting.observation();
      if (kinds.add(item.event().kind()) && represented.size() < REPRESENTATIVE_LIMIT) represented.add(item);
    }
    represented.add(last.observation());
    represented.forEach(item -> evidence.add(new Evidence(item.event().id(), item.event().source(),
        item.event().kind(), item.event().at(), item.description() + " · " + subject.value(), "DIRECT", item.event().origin())));
    String sourceIp = uniqueAddress(episode, true), destinationIp = uniqueAddress(episode, false);
    String confidence = asset != null && episode.stream().allMatch(s -> s.intel().confidence() >= 70) ? "HIGH" : "MEDIUM";
    var gaps = new ArrayList<String>();
    if (selected.limited() || episode.stream().anyMatch(s -> s.intel().limited()))
      gaps.add("일치 지표 중 대표 버전을 표시합니다.");
    if (asset == null && episode.stream().anyMatch(s -> s.asset() != null))
      gaps.add("일부 관측 시점의 Agent 자산 연결 이력이 부족합니다.");
    return new Match(group, title, asset == null ? null : asset.assetUid(), asset == null ? null : asset.name(),
        sourceIp, destinationIp, observed.event().source(), "P2", confidence, observed.event().at(),
        last.observation().event().at(), episode.size(), reasons, gaps, evidence,
        episode.stream().map(s -> s.observation().flowId()).toList())
        .describe("IOC_OBSERVATION", subject.type(), subject.value(), asset == null ? "UNKNOWN" : "CONFIRMED", List.of());
  }

  private static String uniqueAddress(List<Sighting> episode, boolean source) {
    var values = episode.stream().map(s -> source ? s.observation().sourceIp() : s.observation().destinationIp())
        .filter(ip -> !ip.isEmpty()).distinct().limit(2).toList();
    return values.size() == 1 ? values.getFirst() : null;
  }

  private static String displayTime(Instant time) {
    return time == null ? "미지정" : time.toString();
  }

  private static boolean valid(Indicator ioc, Instant at) {
    return (ioc.validFrom() == null || !at.isBefore(ioc.validFrom()))
        && (ioc.expiresAt() == null || at.isBefore(ioc.expiresAt()));
  }

  private static String canonical(String type, String value) {
    if (type == null || value == null || value.isEmpty()) return "";
    try {
      return PriorityHuntIntel.canonical(type, value);
    } catch (IllegalArgumentException e) {
      return "";
    }
  }

  private static String hash(String... parts) {
    return HuntWorkspace.hash(String.join("\0", parts));
  }
}
