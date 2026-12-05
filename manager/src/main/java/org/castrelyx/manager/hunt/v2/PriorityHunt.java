package org.castrelyx.manager.hunt.v2;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Evidence shared by the background detector, the durable queue and investigation handoff. */
public final class PriorityHunt {
  private PriorityHunt() {}

  public record Indicator(String id, String value, String source, int confidence,
                          Instant learnedAt, Instant validFrom, Instant expiresAt, String type) {
    public Indicator {
      if (type == null) type = "ip";
    }
    public Indicator(String id, String value, String source, int confidence, Instant learnedAt,
                     Instant validFrom, Instant expiresAt) {
      this(id, value, source, confidence, learnedAt, validFrom, expiresAt, "ip");
    }
  }
  public record Intel(List<Indicator> indicators, boolean partial, String message) {}
  public record Binding(String sourceId, String assetUid, Instant boundAt, Instant until) {
    public Binding(String sourceId, String assetUid, Instant boundAt) { this(sourceId, assetUid, boundAt, null); }
    public boolean applies(Instant at) {
      return at != null && boundAt != null && !at.isBefore(boundAt) && (until == null || at.isBefore(until));
    }
  }
  public record Telemetry(List<Map<String, Object>> rows, boolean truncated,
                          Instant lastRouterAt, Instant lastAgentAt, Map<String, Instant> sourceLastSeen,
                          boolean coverageTruncated, Map<String, Instant> signalLastSeen,
                          Long examined, Map<String, Map<String,Instant>> sourceSignals, Set<String> clippedSources) {
    public Telemetry(List<Map<String,Object>> rows, boolean truncated, Instant lastRouterAt, Instant lastAgentAt,
                     Map<String,Instant> sourceLastSeen, boolean coverageTruncated, Map<String,Instant> signalLastSeen,
                     Long examined, Map<String,Map<String,Instant>> sourceSignals) {
      this(rows,truncated,lastRouterAt,lastAgentAt,sourceLastSeen,coverageTruncated,signalLastSeen,examined,sourceSignals,Set.of());
    }
    public Telemetry(List<Map<String,Object>> rows, boolean truncated, Instant lastRouterAt, Instant lastAgentAt,
                     Map<String,Instant> sourceLastSeen, boolean coverageTruncated, Map<String,Instant> signalLastSeen) {
      this(rows, truncated, lastRouterAt, lastAgentAt, sourceLastSeen, coverageTruncated, signalLastSeen, null, Map.of());
    }
    public Telemetry(List<Map<String, Object>> rows, boolean truncated, Instant lastRouterAt, Instant lastAgentAt,
                     Map<String, Instant> sourceLastSeen, boolean coverageTruncated) {
      this(rows, truncated, lastRouterAt, lastAgentAt, sourceLastSeen, coverageTruncated, Map.of());
    }
    public Telemetry(List<Map<String, Object>> rows, boolean truncated, Instant lastRouterAt,
                     Instant lastAgentAt, Map<String, Instant> sourceLastSeen) {
      this(rows, truncated, lastRouterAt, lastAgentAt, sourceLastSeen, false);
    }
    public Telemetry(List<Map<String, Object>> rows, boolean truncated, Instant lastRouterAt,
                     Instant lastAgentAt) {
      this(rows, truncated, lastRouterAt, lastAgentAt, Map.of(), false);
    }
  }

  public record Evidence(String id, String source, String kind, Instant at, String summary,
                         String relation, String originId) {
    public Evidence {
      if (relation == null) relation = "OPERATIONAL_ALERT".equals(kind) || (kind != null && kind.startsWith("indicator."))
          ? "CONTEXT" : "DIRECT";
      if (originId == null || originId.isBlank()) originId = source + ":" + id;
    }
    public Evidence(String id, String source, String kind, Instant at, String summary) {
      this(id, source, kind, at, summary, null, null);
    }
  }
  // Stored cases and incidents also pass through this translation when read.
  static String alertTitle(String title) {
    if (title == null) return null;
    return switch (title) {
      case "방화벽의 다중 포트 차단" -> "포트 스캔 의심 · 방화벽 차단";
      case "인증된 센서가 확인한 다중 포트 접근" -> "포트 스캔 의심";
      case "차단 후 같은 연결에서 대상 호스트 인증 성공" -> "포트 스캔 의심 · 이후 로그인 성공";
      case "같은 계정의 반복 인증 실패" -> "비밀번호 추측 의심 · 로그인 반복 실패";
      case "반복 인증 실패 후 로그인 성공" -> "비밀번호 추측 의심 · 반복 실패 후 로그인 성공";
      case "관리자 그룹 변경 후 새 로그인 세션의 외부 통신" -> "관리자 그룹에 추가된 계정의 외부 통신";
      case "root sudo 실행 후 외부 프로세스 통신" -> "관리자 권한 사용 후 외부 통신";
      case "위협 지표 도메인 관측" -> "위협 목록에 등록된 도메인 발견";
      case "위협 지표 SHA-256 관측" -> "위협 목록과 일치하는 파일 발견";
      case "위협 지표 IP 연결 관측" -> "위협 목록에 등록된 IP로 연결";
      case "위협 지표 IP로 주기적인 외부 연결" -> "위협 목록의 IP로 주기적 통신";
      case "처음 관측한 목적지로 주기적 통신" -> "새 외부 IP로 주기적 통신";
      case "처음 관측한 목적지로 주기적 통신 및 Router 경고" -> "새 외부 IP로 주기적 통신 · 연결 경고";
      case "기존 방문 목적지의 주기적 통신" -> "이전에도 접속한 외부 IP로 주기적 통신";
      case "이전 방문이 확인된 목적지로 주기적 통신" -> "이전에도 접속한 외부 IP로 주기적 통신";
      case "자산 귀속 재확인이 필요한 조사 후보" -> "활동이 발생한 자산 재확인 필요";
      default -> title;
    };
  }

  public record Match(String groupKey, String title, String assetUid, String assetName,
                      String sourceIp, String destinationIp, String observer, String priority,
                      String confidence, Instant firstSeenAt, Instant lastSeenAt, int flowCount,
                      List<String> reasons, List<String> gaps, List<Evidence> evidence,
                      @JsonIgnore List<String> flowIds, String detectionKind, String subjectType,
                      String subject, String attribution, List<String> candidateAssets) {
    public Match {
      title = alertTitle(title);
      reasons = List.copyOf(reasons);
      gaps = List.copyOf(gaps);
      evidence = List.copyOf(evidence);
      flowIds = flowIds == null ? List.of() : List.copyOf(flowIds);
      if (detectionKind == null) detectionKind = "IP_PERIODIC";
      if (subjectType == null) subjectType = "ip";
      if (subject == null) subject = destinationIp;
      if (attribution == null) attribution = assetUid == null ? "UNKNOWN" : "CONFIRMED";
      candidateAssets = candidateAssets == null ? List.of() : List.copyOf(candidateAssets);
    }

    public Match(String groupKey, String title, String assetUid, String assetName, String sourceIp, String destinationIp,
                 String observer, String priority, String confidence, Instant firstSeenAt, Instant lastSeenAt,
                 int flowCount, List<String> reasons, List<String> gaps, List<Evidence> evidence, List<String> flowIds) {
      this(groupKey, title, assetUid, assetName, sourceIp, destinationIp, observer, priority, confidence, firstSeenAt,
          lastSeenAt, flowCount, reasons, gaps, evidence, flowIds, null, null, null, null, null);
    }

    public Match(String groupKey, String title, String assetUid, String assetName,
                 String sourceIp, String destinationIp, String observer, String priority,
                 String confidence, Instant firstSeenAt, Instant lastSeenAt, int flowCount,
                 List<String> reasons, List<String> gaps, List<Evidence> evidence) {
      this(groupKey, title, assetUid, assetName, sourceIp, destinationIp, observer, priority,
          confidence, firstSeenAt, lastSeenAt, flowCount, reasons, gaps, evidence, List.of());
    }

    public Match describe(String kind, String type, String value, String status, List<String> candidates) {
      return new Match(groupKey, title, assetUid, assetName, sourceIp, destinationIp, observer, priority, confidence,
          firstSeenAt, lastSeenAt, flowCount, reasons, gaps, evidence, flowIds, kind, type, value, status, candidates);
    }

    public Match withEvidence(List<Evidence> items, List<String> missing) {
      return new Match(groupKey, title, assetUid, assetName, sourceIp, destinationIp, observer, priority, confidence,
          firstSeenAt, lastSeenAt, flowCount, reasons, missing, items, flowIds, detectionKind, subjectType, subject,
          attribution, candidateAssets);
    }

    public Match withAttribution(String uid, String name, String status, List<String> candidates, String reason, String gap) {
      boolean confirmed = "CONFIRMED".equals(status);
      boolean lostConfirmation = !confirmed && "CONFIRMED".equals(attribution);
      return new Match(groupKey, title, confirmed ? uid : null, confirmed ? name : null, sourceIp, destinationIp, observer,
          lostConfirmation && "P1".equals(priority) ? "P2" : priority, lostConfirmation && "P1".equals(priority) ? "MEDIUM" : confidence, firstSeenAt, lastSeenAt,
          flowCount, append(reasons, reason), append(gaps, gap), evidence, flowIds, detectionKind, subjectType,
          subject, status, candidates);
    }

    private static List<String> append(List<String> items, String value) {
      if (value == null || value.isBlank() || items.contains(value)) return items;
      var result = new java.util.ArrayList<>(items);
      result.add(value);
      return result;
    }
  }
  public record SourceCoverage(String source, String assetUid, String status, Instant lastObservationAt, String message) {}
  public record Coverage(String detector, String status, String message, Instant lastObservationAt,
                         Instant from, Instant until, Long examined, Long matches, List<SourceCoverage> sources,
                         Instant lastSuccessAt, @JsonIgnore List<String> indicatorKeys) {
    public Coverage {
      sources = sources == null ? List.of() : List.copyOf(sources);
      indicatorKeys = indicatorKeys == null ? List.of() : List.copyOf(indicatorKeys);
    }
    public Coverage(String detector, String status, String message, Instant lastObservationAt) {
      this(detector, status, message, lastObservationAt, null, null, null, null, List.of());
    }
    public Coverage(String detector, String status, String message, Instant lastObservationAt, Instant from,
                    Instant until, Long examined, Long matches, List<SourceCoverage> sources) {
      this(detector, status, message, lastObservationAt, from, until, examined, matches, sources,
          "READY".equals(status) ? until : null,List.of());
    }
    Coverage withState(String state, String detail, Instant observed) {
      return new Coverage(detector, state, detail, observed, from, until, examined, matches, sources,lastSuccessAt,indicatorKeys);
    }
    Coverage withSuccess(Instant success) {
      return new Coverage(detector,status,message,lastObservationAt,from,until,examined,matches,sources,success,indicatorKeys);
    }
    Coverage withIndicators(List<String> checked) {
      return new Coverage(detector,status,message,lastObservationAt,from,until,examined,matches,sources,lastSuccessAt,checked);
    }
  }
  public record Scan(String status, String message, List<Match> matches, List<Coverage> coverage, List<Coverage> measurements) {
    public Scan(String status, String message, List<Match> matches, List<Coverage> coverage) {
      this(status,message,matches,coverage,coverage);
    }
    public Scan(String status, String message, List<Match> matches) { this(status, message, matches, List.of()); }
  }
  public record Item(String id, Match match, List<String> relatedCaseIds, String changeReason, Instant changedAt) {
    public Item(String id, Match match) { this(id, match, List.of(), null, null); }
  }
  public record Queue(String status, String message, Instant lastAttemptAt, Instant lastSuccessAt,
                      List<Item> cases, List<Coverage> coverage) {
    public Queue(String status, String message, Instant lastAttemptAt, Instant lastSuccessAt, List<Item> cases) {
      this(status, message, lastAttemptAt, lastSuccessAt, cases, List.of());
    }
  }
}
