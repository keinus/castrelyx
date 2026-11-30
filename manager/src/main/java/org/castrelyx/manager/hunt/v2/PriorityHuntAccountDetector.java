package org.castrelyx.manager.hunt.v2;

import static org.castrelyx.manager.hunt.v2.PriorityHuntCorrelator.*;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.castrelyx.manager.asset.Asset;

/** Reconstructs ordered account activity from distinct, authenticated observations on one endpoint. */
public final class PriorityHuntAccountDetector {
  private PriorityHuntAccountDetector() {}

  private static final Duration FAILURE_WINDOW = Duration.ofMinutes(10);
  private static final Duration CHAIN_WINDOW = Duration.ofMinutes(30);
  private static final Set<String> FAILURES = Set.of("auth.login.failure", "pam.authentication.failure");
  private static final Set<String> PRIVILEGES = Set.of("auth.privilege.assigned", "auth.privilege.sudo");
  private static final String LOGIN = "auth.login.success";
  private static final String ASSIGNED = "auth.privilege.assigned";
  private static final String SUDO = "auth.privilege.sudo";
  private static final String MEMBERSHIP = "account.privilege.add";
  private static final Pattern DOMAIN_SID = Pattern.compile("S-1-5-21-(?:[0-9]{1,10}-){3}[0-9]{1,10}");
  private static final Set<String> GENERIC_ACCOUNTS = Set.of("unknown", "null", "none", "anonymous",
      "system", "local service", "network service", "nobody",
      "shared", "daemon", "systemd", "n/a", "anonymous logon");
  private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}_@.-]{1,96}");
  private static final Pattern GUID = Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
  private static final Pattern HEX_LUID = Pattern.compile("0x[0-9a-f]{1,16}");
  private static final Pattern DECIMAL_ID = Pattern.compile("[0-9]{1,20}");
  private static final Comparator<Event> ORDER = Comparator.comparing(Event::at).thenComparing(Event::id);

  private record Scope(String source, String asset) {}
  private record Event(String id, String kind, Instant at, String principal, String session,
                       String guid, Map<String,Object> row) {}
  private record Connection(Event network, Event process, Event privilege, Event session, boolean direct, boolean verified) {}

  private static final class Episode {
    final List<Event> failures;
    final Instant deadline;
    final Map<String,Event> newSessions = new LinkedHashMap<>();
    final Map<String,Event> sudoProcesses = new HashMap<>();
    Event login, assigned, addition, sudo;
    Connection connection;

    Episode(List<Event> failures) {
      this.failures = new ArrayList<>(failures);
      this.deadline = failures.getFirst().at.plus(CHAIN_WINDOW);
    }
    boolean followingLogin(Event event) {
      return login != null && event.at.isAfter(login.at) && !event.at.isAfter(deadline);
    }
  }

  public static List<PriorityHunt.Match> correlate(List<Map<String,Object>> rows, List<Asset> assets,
      List<PriorityHunt.Binding> bindings, Instant asOf) {
    var inventory = new HashMap<String,Asset>();
    for (var asset : assets) inventory.put(asset.assetUid(), asset);
    var bindingsBySource = new HashMap<String,List<PriorityHunt.Binding>>();
    for (var binding : bindings)
      bindingsBySource.computeIfAbsent(binding.sourceId(), ignored -> new ArrayList<>()).add(binding);
    var groups = new HashMap<Scope,List<Event>>();
    for (var row : rows) {
      if (!"AGENT".equals(row.get("source_type"))) continue;
      String source = value(row, "source_id"), uid = value(row, "observed_asset_uid");
      if (source.isEmpty() || uid.isEmpty()) continue;
      var event = parse(row, asOf);
      if (event == null) continue;
      groups.computeIfAbsent(new Scope(source, uid), ignored -> new ArrayList<>()).add(event);
    }
    var matches = new ArrayList<PriorityHunt.Match>();
    for (var entry : groups.entrySet()) {
      var scope = entry.getKey();
      var sourceBindings = bindingsBySource.getOrDefault(scope.source, List.of());
      for (var episode : sequences(entry.getValue()))
        matches.add(match(scope, inventory.get(scope.asset), sourceBindings, episode, asOf));
    }
    matches.sort(Comparator.comparing(PriorityHunt.Match::lastSeenAt).reversed().thenComparing(PriorityHunt.Match::groupKey));
    return List.copyOf(matches);
  }

  private static Event parse(Map<String,Object> row, Instant asOf) {
    String kind = value(row, "event_type"), outcome = value(row, "outcome").toLowerCase(Locale.ROOT);
    String id = value(row, "id");
    Instant at = instant(value(row, "at"));
    if (id.isEmpty() || at == null || at.isAfter(asOf)) return null;
    String code = value(row,"event_code");
    boolean network = kind.equals("process.network");
    if (network) {
      if (!outgoing(row)) return null;
    } else if (FAILURES.contains(kind)) {
      if (!outcome.isEmpty() && !outcome.equals("failure")
          || !code.isEmpty() && (!code.equals("4625") || !windowsAudit(row))) return null;
    } else if (kind.equals(LOGIN)) {
      if (!outcome.isEmpty() && !outcome.equals("success") || explicitAuditFailure(row)
          || !code.isEmpty() && (!code.equals("4624") || !windowsAudit(row))) return null;
    } else if (kind.equals(MEMBERSHIP)) {
      if (!auditedPrivilegedAddition(row, outcome)) return null;
    } else if (PRIVILEGES.contains(kind)) {
      if (!outcome.equals("success")) return null;
      if (kind.equals("auth.privilege.assigned")
          && (!code.equals("4672") || !windowsAudit(row) || explicitAuditFailure(row))) return null;
      if (kind.equals("auth.privilege.sudo") && !value(row,"sudo_run_as").equals("root")) return null;
    } else if (!kind.equals("process.start")) return null;
    String principal = principal(row, kind.equals("auth.privilege.sudo") ? value(row,"sudo_caller") : value(row,"actor"));
    // A named but unusable account cannot be recast as anonymous host context.
    if (!kind.equals(MEMBERSHIP) && principal.isEmpty()
        && (!(network || kind.equals("process.start")) || !value(row, "actor").isEmpty())) return null;
    String session = sessionId(value(row,"session_id"), !code.isEmpty() && windowsAudit(row));
    String guid = value(row, "process_guid").replace("{", "").replace("}", "").toLowerCase(Locale.ROOT);
    if (!GUID.matcher(guid).matches() || guid.replace("-", "").matches("0+")) guid = "";
    return new Event(id, kind, at, principal, session, guid, row);
  }

  private static String sessionId(String value, boolean windowsAudit) {
    String id = value.toLowerCase(Locale.ROOT);
    if (HEX_LUID.matcher(id).matches()) id = Long.toUnsignedString(Long.parseUnsignedLong(id.substring(2),16));
    else if (DECIMAL_ID.matcher(id).matches()) {
      try { id = Long.toUnsignedString(Long.parseUnsignedLong(id)); }
      catch (NumberFormatException ignored) { return ""; }
    } else if (windowsAudit || id.startsWith("0x")) return "";
    if (Set.of("", "0", "-", "?", "unknown", "null", "unset").contains(id)
        || !windowsAudit && id.equals("4294967295") || id.matches("\\{?0{8}(?:-0{4}){3}-0{12}\\}?")) return "";
    return id;
  }

  private static boolean auditedPrivilegedAddition(Map<String,Object> row, String outcome) {
    if (!(outcome.isEmpty() || outcome.equals("success") || outcome.equals("unknown"))) return false;
    // Older Agent records kept "unknown" even for these successful native group-add audit IDs.
    if (explicitAuditFailure(row) || !windowsAudit(row) || !outcome.equals("success")
        && !value(row,"provider").equalsIgnoreCase("Microsoft-Windows-Security-Auditing")) return false;
    String group = value(row,"group_sid");
    if (!DOMAIN_SID.matcher(value(row,"member_sid")).matches()) return false;
    return switch (value(row,"event_code")) {
      case "4732" -> group.equals("S-1-5-32-544"); // BUILTIN Administrators (local)
      case "4728" -> DOMAIN_SID.matcher(group).matches() && group.endsWith("-512"); // Domain Admins
      case "4756" -> DOMAIN_SID.matcher(group).matches() && group.endsWith("-519"); // Enterprise Admins
      default -> false;
    };
  }

  private static boolean explicitAuditFailure(Map<String,Object> row) {
    return Set.of("0","false","failure").contains(value(row,"audit_success").toLowerCase(Locale.ROOT));
  }

  private static boolean windowsAudit(Map<String,Object> row) {
    return windowsSource(row, "Microsoft-Windows-Security-Auditing", "Security");
  }

  private static boolean windowsSource(Map<String,Object> row, String expectedProvider, String expectedChannel) {
    String provider = value(row,"provider"), channel = value(row,"channel");
    return provider.isEmpty() ? channel.equalsIgnoreCase(expectedChannel)
        : provider.equalsIgnoreCase(expectedProvider) && (channel.isEmpty() || channel.equalsIgnoreCase(expectedChannel));
  }

  private static String principal(Map<String,Object> row, String actor) {
    String realm = value(row, "realm");
    int separator = actor.indexOf('\\');
    if (separator >= 0) {
      String prefix = actor.substring(0, separator);
      if (!realm.isEmpty() && !realm.equalsIgnoreCase(prefix)) return "";
      realm = prefix;
      actor = actor.substring(separator + 1);
    }
    String folded = actor.toLowerCase(Locale.ROOT);
    if (!NAME.matcher(actor).matches() || !realm.isEmpty() && !NAME.matcher(realm).matches()
        || GENERIC_ACCOUNTS.contains(folded) || folded.equals("-") || folded.startsWith("dwm-")
        || folded.startsWith("umfd-") || folded.startsWith("shared-") || folded.startsWith("shared_")
        || "true".equalsIgnoreCase(value(row, "account_shared"))) return "";
    // In the absence of a Windows realm preserve the case of case-sensitive Unix logins.
    return realm.isEmpty() ? actor : realm.toLowerCase(Locale.ROOT) + "\\" + folded;
  }

  private static boolean outgoing(Map<String,Object> row) {
    var src = address(value(row, "src_ip"));
    var dst = address(value(row, "dst_ip"));
    String initiated = value(row, "initiated").toLowerCase(Locale.ROOT);
    String state = value(row,"connection_state").toUpperCase(Locale.ROOT);
    // Sysmon event 3 records an observed process connection. Generic Initiated only identifies direction.
    boolean connected = established(row) || Set.of("ESTABLISHED", "CONNECTED").contains(state)
        || state.isEmpty() && "3".equals(value(row,"event_code"))
            && windowsSource(row, "Microsoft-Windows-Sysmon", "Microsoft-Windows-Sysmon/Operational");
    if (!connected || src == null || dst == null || src.equals(dst) || !external(dst)
        || port(row.get("src_port")) == 0 || port(row.get("dst_port")) == 0
        || !Set.of("tcp","udp").contains(value(row,"protocol").toLowerCase(Locale.ROOT))
        || Set.of("failure","failed","denied","blocked").contains(value(row,"outcome").toLowerCase(Locale.ROOT)))
      return false;
    if (!initiated.isEmpty()) return Set.of("true","1").contains(initiated)
        && (outbound(row,src) || external(src) && value(row,"local_orig").isEmpty() && value(row,"local_resp").isEmpty());
    return outbound(row,src);
  }

  private static List<Episode> sequences(List<Event> events) {
    events.sort(ORDER);
    var seen = new HashSet<String>();
    var distinctFailures = new HashSet<List<String>>();
    var pending = new HashMap<String,ArrayDeque<Event>>();
    var lastByPrincipal = new HashMap<String,Episode>();
    var episodes = new ArrayList<Episode>();
    var starts = new HashMap<String,List<Event>>();
    for (var event : events) {
      if (seen.add(event.id) && event.kind.equals("process.start") && !event.guid.isEmpty())
        starts.computeIfAbsent(event.guid, ignored -> new ArrayList<>()).add(event);
    }
    seen.clear();
    var seenWindowsSessions = new HashSet<String>();
    for (var event : events) {
      if (!seen.add(event.id)) continue;
      if (FAILURES.contains(event.kind)) {
        String nativeId = value(event.row,"native_event_id");
        var observation = nativeId.isEmpty() ? List.of(event.at.toString(),event.principal,event.session,value(event.row,"src_ip"))
            : List.of(nativeId);
        if (!distinctFailures.add(observation)) continue;
        var attempts = pending.computeIfAbsent(event.principal, ignored -> new ArrayDeque<>());
        while (!attempts.isEmpty() && event.at.isAfter(attempts.getFirst().at.plus(FAILURE_WINDOW))) attempts.removeFirst();
        if (attempts.size() == 5) attempts.removeFirst();
        attempts.addLast(event);
        var prior = lastByPrincipal.get(event.principal);
        if (attempts.size() == 5 && (prior == null || prior.login != null || event.at.isAfter(prior.deadline))) {
          var episode = new Episode(List.copyOf(attempts));
          episodes.add(episode);
          lastByPrincipal.put(event.principal,episode);
          attempts.clear();
        } else if (prior != null && prior.login == null && !event.at.isAfter(prior.deadline)) prior.failures.add(event);
      } else if (event.kind.equals(LOGIN)) {
        var episode = lastByPrincipal.get(event.principal);
        boolean newSession = !event.session.isEmpty() && value(event.row,"event_code").equals("4624")
            && seenWindowsSessions.add(event.session);
        if (episode != null && episode.login == null && !event.at.isAfter(episode.deadline)
            && episode.failures.get(4).at.isBefore(event.at)
            && episode.failures.stream().anyMatch(failure -> sameOrigin(failure,event))) {
          episode.login = event;
        }
        if (newSession) {
          for (var candidate : episodes) {
            if (candidate.followingLogin(event) && candidate.addition != null && candidate.addition.at.isBefore(event.at)
                && !candidate.login.session.isEmpty() && !candidate.login.session.equals(event.session)
                && candidate.login.principal.equals(event.principal)
                && value(candidate.addition.row,"member_sid").equals(value(event.row,"auth_target_sid")))
              candidate.newSessions.put(event.session,event);
          }
        }
        var attempts = pending.get(event.principal);
        if (attempts != null) attempts.removeIf(failure -> failure.at.isBefore(event.at) && sameOrigin(failure,event));
      } else if (PRIVILEGES.contains(event.kind) || event.kind.equals(MEMBERSHIP)) {
        var eligible = episodes.stream().filter(episode -> episode.followingLogin(event) && affects(episode.login,event)).toList();
        if (eligible.size() != 1) continue;
        var episode = eligible.getFirst();
        switch (event.kind) {
          case MEMBERSHIP -> { if (episode.addition == null) episode.addition = event; }
          case ASSIGNED -> { if (episode.assigned == null) episode.assigned = event; }
          case SUDO -> {
            if (episode.sudo == null || episode.sudo.session.isEmpty() && !event.session.isEmpty()) episode.sudo = event;
            if (!event.guid.isEmpty()) episode.sudoProcesses.putIfAbsent(event.guid,event);
          }
        }
      } else if (event.kind.equals("process.network")) {
        connect(episodes,event,starts.getOrDefault(event.guid,List.of()));
      }
    }
    return episodes;
  }

  private static boolean compatible(String a, String b) {
    return a.isEmpty() || b.isEmpty() || a.equals(b);
  }

  private static boolean sameOrigin(Event failure, Event login) {
    return compatible(failure.session,login.session) && compatible(value(failure.row,"src_ip"),value(login.row,"src_ip"));
  }

  private static boolean affects(Event login, Event privilege) {
    // The change's Subject* fields identify the administrator. MemberSid identifies the affected account.
    boolean windows = value(login.row,"event_code").equals("4624");
    if (privilege.kind.equals(MEMBERSHIP))
      return windows && value(login.row,"auth_target_sid").equals(value(privilege.row,"member_sid"));
    return (privilege.kind.equals(ASSIGNED) == windows) && login.principal.equals(privilege.principal)
        && compatible(login.session,privilege.session);
  }

  private static void connect(List<Episode> episodes, Event network, List<Event> starts) {
    if (starts.size() > 1) return;
    Event start = starts.isEmpty() ? null : starts.getFirst();
    if (start != null && (!start.at.isBefore(network.at) || !compatible(start.session,network.session))) return;
    var options = new LinkedHashMap<Episode,Connection>();
    for (var episode : episodes) {
      if (!episode.followingLogin(network)) continue;
      var option = connection(episode,network,start);
      if (option != null) options.put(episode,option);
    }
    var verified = options.entrySet().stream().filter(e -> e.getValue().verified).toList();
    var direct = options.entrySet().stream().filter(e -> e.getValue().direct).toList();
    var strongest = !verified.isEmpty() ? verified : !direct.isEmpty() ? direct : List.copyOf(options.entrySet());
    if (strongest.size() != 1) return;
    var chosen = strongest.getFirst();
    var episode = chosen.getKey();
    var next = chosen.getValue();
    var previous = episode.connection;
    if (previous == null || next.verified && !previous.verified || next.direct && !previous.direct
        || !previous.verified && previous.privilege == null && next.privilege != null) episode.connection = next;
  }

  private static Connection connection(Episode episode, Event network, Event start) {
    Event login = episode.login;
    String observed = !network.session.isEmpty() ? network.session : start != null ? start.session : "";
    Event renewal = episode.newSessions.get(observed);
    Event sudo = episode.sudoProcesses.getOrDefault(network.guid,episode.sudo);
    Event privilege = episode.addition != null ? episode.addition : sudo != null ? sudo : episode.assigned;
    Event session = renewal != null ? renewal : login;
    if (!compatible(session.session,observed) || privilege != null && !privilege.at.isBefore(network.at)) return null;
    Event bridge = network.session.isEmpty() ? start : null;
    boolean direct = !observed.isEmpty() && observed.equals(session.session)
        && (bridge == null || !bridge.at.isBefore(session.at));
    boolean sudoProcess = sudo != null && start != null && !sudo.guid.isEmpty() && sudo.guid.equals(start.guid)
        && !login.session.isEmpty() && login.session.equals(start.session)
        && !start.at.isBefore(login.at) && !start.at.isAfter(sudo.at);
    boolean viaSudo = sudo != null && (sudoProcess || !login.session.isEmpty() && login.session.equals(sudo.session));
    boolean verified = direct && (renewal != null || viaSudo)
        && (sudoProcess || bridge == null || !bridge.at.isBefore(privilege.at));
    // A process running under sudo may report its effective user as root. The verified session must independently match.
    if (!sameProcessAccount(network,login,verified && viaSudo)
        || start != null && !sameProcessAccount(start,login,verified && viaSudo)) return null;
    if (episode.addition != null && renewal == null) direct = false;
    return new Connection(network,sudoProcess ? start : bridge != null && direct ? bridge : null,privilege,renewal,direct,verified);
  }

  private static boolean sameProcessAccount(Event process, Event login, boolean runsAsRoot) {
    return compatible(process.principal,login.principal) || runsAsRoot && process.principal.equals("root");
  }

  private static PriorityHunt.Match match(Scope scope, Asset asset, List<PriorityHunt.Binding> bindings,
                                          Episode episode, Instant asOf) {
    var evidence = new ArrayList<PriorityHunt.Evidence>();
    var reasons = new ArrayList<String>();
    var gaps = new ArrayList<String>();
    var anchor = episode.failures.getFirst();
    for (var failure : episode.failures) evidence.add(proof(scope,failure,"로그인 인증 실패","DIRECT"));
    reasons.add("같은 Agent·자산·계정에서 10분 이내에 서로 다른 인증 실패 5건을 확인했습니다.");
    var login = episode.login;
    var link = episode.connection;
    if (login != null) {
      evidence.add(proof(scope,login,"같은 계정의 로그인 성공","DIRECT"));
      reasons.add("첫 실패 후 30분 안에 같은 계정의 로그인 성공을 확인했습니다.");
      if (episode.assigned != null) {
        boolean same = !login.session.isEmpty() && login.session.equals(episode.assigned.session);
        evidence.add(proof(scope,episode.assigned,"로그인 시 특수 권한 할당 (Windows 4672)",same ? "DIRECT" : "CONTEXT"));
      }
      if (episode.sudo != null) {
        Event sudo = link != null && link.verified && link.privilege.kind.equals(SUDO) ? link.privilege : episode.sudo;
        boolean same = !login.session.isEmpty() && login.session.equals(sudo.session) || link != null && link.verified;
        evidence.add(proof(scope,sudo,"호출 계정이 root로 sudo 실행",same ? "DIRECT" : "CONTEXT"));
        if (!same) gaps.add("sudo 실행을 로그인 세션에 직접 연결할 식별자가 부족합니다.");
      }
      if (episode.addition != null) {
        evidence.add(proof(scope,episode.addition,"로그인 계정 SID의 관리자 그룹 변경 (Windows "
            + value(episode.addition.row,"event_code") + " · " + value(episode.addition.row,"group_sid") + ")","DIRECT"));
        Event renewed = link != null && link.session != null ? link.session : episode.newSessions.values().stream().findFirst().orElse(null);
        if (renewed == null) gaps.add("그룹 변경 이후 같은 SID로 만든 새 로그인 세션을 확인하지 못했습니다.");
        else evidence.add(proof(scope,renewed,"그룹 변경 후 동일 SID의 새 로그인 세션 생성","DIRECT"));
      }
      if (episode.addition == null && episode.sudo == null) {
        if (episode.assigned != null) gaps.add("4672는 로그인 때 할당한 권한입니다. 관리자 그룹 변경 또는 권한 실행 근거가 부족합니다.");
        else gaps.add("성공한 권한 실행 또는 관리자 그룹 변경 근거가 부족합니다.");
      }
      if (link == null) gaps.add("계정에 연결되는 외부 프로세스 통신 근거가 부족합니다.");
      else {
        if (link.process != null) evidence.add(proof(scope,link.process,"로그인 세션과 외부 연결의 프로세스 GUID 일치","DIRECT"));
        evidence.add(proof(scope,link.network,"외부 연결 · " + value(link.network.row,"dst_ip") + " ["
            + port(link.network.row.get("dst_port")) + "]",link.direct ? "DIRECT" : "CONTEXT"));
        if (!link.verified) gaps.add("외부 프로세스 통신을 권한 행사 이후의 세션에 직접 연결할 근거가 부족합니다.");
      }
    }
    evidence.sort(Comparator.comparing(PriorityHunt.Evidence::at).thenComparing(PriorityHunt.Evidence::id));
    var owners = new TreeSet<String>();
    boolean bound = asset != null;
    for (var item : evidence) {
      var atEvent = bindings.stream().filter(binding -> binding.applies(item.at())).map(PriorityHunt.Binding::assetUid).distinct().toList();
      owners.addAll(atEvent);
      bound &= atEvent.size() == 1 && scope.asset.equals(atEvent.getFirst());
    }
    boolean conflict = owners.stream().anyMatch(owner -> !scope.asset.equals(owner));
    if (conflict) {
      owners.add(scope.asset);
      gaps.add(PriorityHuntCorrelator.ATTRIBUTION_CONFLICT);
    } else if (!bound) gaps.add("관측 당시의 Agent와 자산 연결 이력을 모두 확인하지 못했습니다.");
    boolean strong = bound && link != null && link.verified;
    if (strong) reasons.add(link.session != null
        ? "관리자 그룹 변경 후 생성된 새 로그인 세션과 외부 프로세스 통신을 직접 연결하고 당시 자산을 확인했습니다."
        : "root sudo 실행과 외부 프로세스 통신을 세션 또는 프로세스 식별자로 직접 연결하고 당시 자산을 확인했습니다.");
    else if (asOf.isBefore(episode.deadline)) reasons.add("후속 추적 중 · 관측 종료 예정 " + episode.deadline);
    else reasons.add("후속 추적 종료 · " + (login == null && bound ? "확인한 범위에서 추가 근거 없음" : "필수 자료 부족")
        + " (" + anchor.at + " ~ " + episode.deadline + ")");
    var ids = evidence.stream().map(e -> eventFlowId("AGENT",e.kind(),e.source(),e.id(),e.at(),scope.asset)).toList();
    String key = groupKey(scope.source,scope.asset,anchor.principal,anchor.id,anchor.at);
    String title = login == null ? "같은 계정의 반복 인증 실패" : "반복 인증 실패 후 로그인 성공";
    if (strong) title = link.session != null ? "관리자 그룹 변경 후 새 로그인 세션의 외부 통신" : "root sudo 실행 후 외부 프로세스 통신";
    return new PriorityHunt.Match(key, title,
        bound ? scope.asset : null, bound ? asset.name() : null,
        link == null ? value(anchor.row,"src_ip") : value(link.network.row,"src_ip"),
        link == null ? "" : value(link.network.row,"dst_ip"), scope.source,
        strong ? "P1" : login == null ? "P3" : "P2", strong ? "HIGH" : login == null ? "LOW" : "MEDIUM",
        anchor.at,evidence.getLast().at(),evidence.size(),reasons,gaps,evidence,ids,"ACCOUNT_SEQUENCE","account",anchor.principal,
        bound ? "CONFIRMED" : conflict ? "AMBIGUOUS" : "UNKNOWN", bound ? List.of() : List.copyOf(owners));
  }

  private static String groupKey(String observer, String asset, String principal, String id, Instant at) {
    return HuntWorkspace.hash(String.join("\0","account-sequence-v2",observer,asset,principal,id,at.toString()));
  }

  /** Public incidents require the current detector's original-source proof, including the post-change logon on Windows. */
  static boolean verifiedP1(PriorityHunt.Match match) {
    if (!"ACCOUNT_SEQUENCE".equals(match.detectionKind()) || !"P1".equals(match.priority())
        || !"CONFIRMED".equals(match.attribution()) || match.assetUid() == null || match.subject() == null) return false;
    var direct = match.evidence().stream().filter(e -> "DIRECT".equals(e.relation()) && Objects.equals(e.source(),match.observer()))
        .sorted(Comparator.comparing(PriorityHunt.Evidence::at)).toList();
    var anchor = direct.stream().filter(e -> FAILURES.contains(e.kind())
        && match.groupKey().equals(groupKey(match.observer(),match.assetUid(),match.subject(),e.id(),e.at()))).findFirst();
    if (anchor.isEmpty()) return false;
    Instant at = anchor.get().at();
    var failures = new HashSet<String>();
    Instant thresholdAt = null, loginAt = null, sudoAt = null, addedAt = null, newSessionAt = null;
    for (var e : direct) {
      if (e.at().isBefore(at) || e.at().isAfter(at.plus(CHAIN_WINDOW))) continue;
      if (FAILURES.contains(e.kind()) && !e.at().isAfter(at.plus(FAILURE_WINDOW))) {
        if (failures.add(e.originId()) && failures.size() == 5) thresholdAt = e.at();
      } else if (e.kind().equals(LOGIN) && thresholdAt != null && e.at().isAfter(thresholdAt)) {
        if (loginAt == null) loginAt = e.at();
        else if (addedAt != null && e.at().isAfter(addedAt) && newSessionAt == null) newSessionAt = e.at();
      } else if (loginAt != null && e.at().isAfter(loginAt)) {
        if (e.kind().equals(MEMBERSHIP) && addedAt == null) addedAt = e.at();
        if (e.kind().equals(SUDO) && sudoAt == null) sudoAt = e.at();
        if (e.kind().equals("process.network") && (sudoAt != null && e.at().isAfter(sudoAt)
            || newSessionAt != null && e.at().isAfter(newSessionAt))) return true;
      }
    }
    return false;
  }

  private static PriorityHunt.Evidence proof(Scope scope, Event e, String summary, String relation) {
    return new PriorityHunt.Evidence(e.id,scope.source,e.kind,e.at,summary,relation,eventOrigin(scope.source,e.id,e.at));
  }
}
