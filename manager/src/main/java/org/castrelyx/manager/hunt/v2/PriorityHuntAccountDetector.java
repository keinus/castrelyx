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
  private static final String MEMBERSHIP = "account.privilege.add";
  private static final Pattern DOMAIN_SID = Pattern.compile("S-1-5-21-(?:[0-9]{1,10}-){3}[0-9]{1,10}");
  private static final Set<String> GENERIC_ACCOUNTS = Set.of("unknown", "null", "none", "anonymous",
      "system", "local service", "network service", "nobody",
      "shared", "daemon", "systemd", "n/a", "anonymous logon");
  private static final Set<String> RESTRICTED_ACCOUNTS = Set.of("guest", "administrator", "root");
  private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}_@.-]{1,96}");
  private static final Pattern GUID = Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
  private static final Comparator<Event> ORDER = Comparator.comparing(Event::at).thenComparing(Event::id);

  private record Scope(String source, String asset) {}
  private record Event(String id, String kind, Instant at, String principal, String session,
                       String guid, Map<String,Object> row) {}
  private record Login(List<Event> failures, Event event) {}
  private record Chain(Login login, Event privilege) {}
  private record Completion(Chain chain, Event network, Event process, boolean direct) {}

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
      if (source.isEmpty() || uid.isEmpty() || !inventory.containsKey(uid)) continue;
      var event = parse(row, asOf);
      if (event == null) continue;
      var owners = bindingsBySource.getOrDefault(source, List.of()).stream()
          .filter(binding -> binding.applies(event.at)).map(PriorityHunt.Binding::assetUid).distinct().toList();
      if (owners.size() != 1 || !uid.equals(owners.getFirst())) continue;
      groups.computeIfAbsent(new Scope(source, uid), ignored -> new ArrayList<>()).add(event);
    }
    var matches = new ArrayList<PriorityHunt.Match>();
    for (var entry : groups.entrySet()) {
      var scope = entry.getKey();
      for (var completion : sequences(entry.getValue()))
        matches.add(match(scope, inventory.get(scope.asset), completion));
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
    if (Set.of("4624","4625","4672").contains(code) && !windowsAudit(row)) return null;
    boolean network = kind.equals("process.network");
    if (network) {
      if (!outgoing(row)) return null;
    } else if (FAILURES.contains(kind)) {
      if (!outcome.isEmpty() && !outcome.equals("failure")) return null;
    } else if (kind.equals("auth.login.success")) {
      if (!outcome.isEmpty() && !outcome.equals("success")) return null;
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
    if (!kind.equals(MEMBERSHIP) && principal.isEmpty() && (!network || !value(row, "actor").isEmpty())) return null;
    String session = value(row, "session_id").toLowerCase(Locale.ROOT);
    if (session.matches("(?:0x)?0+|[-?]|unknown|null|\\{?0{8}(?:-0{4}){3}-0{12}\\}?")) session = "";
    String guid = value(row, "process_guid").replace("{", "").replace("}", "").toLowerCase(Locale.ROOT);
    if (!GUID.matcher(guid).matches() || guid.replace("-", "").matches("0+")) guid = "";
    return new Event(id, kind, at, principal, session, guid, row);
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
    String provider = value(row,"provider"), channel = value(row,"channel");
    return provider.isEmpty() ? channel.equalsIgnoreCase("Security")
        : provider.equalsIgnoreCase("Microsoft-Windows-Security-Auditing")
            && (channel.isEmpty() || channel.equalsIgnoreCase("Security"));
  }

  private static boolean affects(Login login, Event privilege) {
    // Group-change Subject* fields identify the administrator performing the change.
    if (privilege.kind.equals(MEMBERSHIP))
      return windowsAudit(login.event.row) && value(login.event.row,"event_code").equals("4624")
          && value(login.event.row,"auth_target_sid").equals(value(privilege.row,"member_sid"));
    return login.event.principal.equals(privilege.principal) && compatible(login.event.session,privilege.session);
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
    boolean connected = established(row) || Set.of("ESTABLISHED", "CONNECTED").contains(state);
    if (src == null || dst == null || src.equals(dst) || !external(dst)
        || port(row.get("src_port")) == 0 || port(row.get("dst_port")) == 0
        || !Set.of("tcp","udp").contains(value(row,"protocol").toLowerCase(Locale.ROOT))
        || !state.isEmpty() && !connected
        || Set.of("failure","failed","denied","blocked").contains(value(row,"outcome").toLowerCase(Locale.ROOT)))
      return false;
    if (!initiated.isEmpty()) return Set.of("true","1").contains(initiated)
        && (outbound(row,src) || external(src) && value(row,"local_orig").isEmpty() && value(row,"local_resp").isEmpty());
    return connected && outbound(row,src);
  }

  private static List<Completion> sequences(List<Event> events) {
    events.sort(ORDER);
    var seen = new HashSet<String>();
    var failures = new HashMap<String,List<Event>>();
    var logins = new ArrayList<Login>();
    var chains = new ArrayList<Chain>();
    var starts = new HashMap<String,List<Event>>();
    var completed = new LinkedHashMap<Login,Completion>();
    var failureObservations = new HashSet<List<String>>();
    for (var e : events) {
      if (!seen.add(e.id)) continue;
      if (FAILURES.contains(e.kind)) {
        // Distinct envelopes carrying the same failed attempt must not inflate the threshold.
        if (failureObservations.add(List.of(e.at.toString(),e.principal,e.session,value(e.row,"src_ip"))))
          failures.computeIfAbsent(e.principal, ignored -> new ArrayList<>()).add(e);
      } else if (e.kind.equals("auth.login.success")) {
        var prior = failures.get(e.principal);
        if (prior != null) {
          var burst = failureBurst(prior, e);
          if (!burst.isEmpty()) logins.add(new Login(burst, e));
          // A successful login from another address or session must not consume these attempts.
          prior.removeIf(failure -> failure.at.isBefore(e.at) && compatible(failure.session,e.session)
              && compatible(value(failure.row,"src_ip"),value(e.row,"src_ip")));
        }
      } else if (PRIVILEGES.contains(e.kind) || e.kind.equals(MEMBERSHIP)) {
        var eligible = logins.stream().filter(login -> within(login,e) && login.event.at.isBefore(e.at)
            && affects(login,e)).toList();
        if (eligible.size() == 1) chains.add(new Chain(eligible.getFirst(), e));
      } else if (e.kind.equals("process.start")) {
        if (!e.guid.isEmpty()) starts.computeIfAbsent(e.guid, ignored -> new ArrayList<>()).add(e);
      } else {
        var options = new LinkedHashMap<Login,Completion>();
        for (var chain : chains) {
          var option = complete(chain, e, starts.getOrDefault(e.guid, List.of()));
          if (option != null) options.merge(chain.login, option, PriorityHuntAccountDetector::stronger);
        }
        var direct = options.values().stream().filter(Completion::direct).toList();
        Completion chosen = direct.size() == 1 ? direct.getFirst()
            : options.size() == 1 ? options.values().iterator().next() : null;
        if (chosen != null) completed.merge(chosen.chain.login, chosen, PriorityHuntAccountDetector::stronger);
      }
    }
    return List.copyOf(completed.values());
  }

  private static Completion stronger(Completion first, Completion later) {
    if (first.direct != later.direct) return later.direct ? later : first;
    // Preserve a verified change of group membership when a routine 4672 also describes this logon.
    return !first.chain.privilege.kind.equals(MEMBERSHIP) && later.chain.privilege.kind.equals(MEMBERSHIP) ? later : first;
  }

  private static boolean compatible(String a, String b) {
    return a.isEmpty() || b.isEmpty() || a.equals(b);
  }

  private static boolean within(Login login, Event event) {
    return !event.at.isAfter(login.failures.getFirst().at.plus(CHAIN_WINDOW));
  }

  private static List<Event> failureBurst(List<Event> failures, Event login) {
    var prior = failures.stream().filter(e -> e.at.isBefore(login.at)
        && !e.at.isBefore(login.at.minus(CHAIN_WINDOW)) && compatible(e.session, login.session)
        && compatible(value(e.row,"src_ip"),value(login.row,"src_ip"))).toList();
    for (int end = prior.size(); end >= 5; end--) {
      var burst = prior.subList(end - 5, end);
      if (!burst.getLast().at.isAfter(burst.getFirst().at.plus(FAILURE_WINDOW))) return List.copyOf(burst);
    }
    return List.of();
  }

  private static Completion complete(Chain chain, Event network, List<Event> starts) {
    var login = chain.login.event;
    boolean membership = chain.privilege.kind.equals(MEMBERSHIP);
    String recipientSession = membership ? "" : chain.privilege.session;
    if (!chain.privilege.at.isBefore(network.at) || !within(chain.login,network)
        || !compatible(login.principal,network.principal)
        || !compatible(login.session,network.session) || !compatible(recipientSession,network.session)) return null;
    boolean sameSession = !login.session.isEmpty() && (membership || login.session.equals(recipientSession));
    boolean direct = sameSession && login.session.equals(network.session);
    Event bridge = null;
    if (!starts.isEmpty()) {
      // A stable process GUID has one start on this source. Conflicting starts cannot prove the session.
      if (starts.size() != 1) return null;
      var start = starts.getFirst();
      if (!start.at.isBefore(network.at) || !compatible(start.principal, login.principal)
          || !compatible(start.session,login.session) || !compatible(start.session,recipientSession)) return null;
      if (!direct && sameSession && !start.at.isBefore(login.at) && start.session.equals(login.session)) {
        bridge = start;
        direct = true;
      }
    }
    String account = login.principal.substring(login.principal.lastIndexOf('\\') + 1).toLowerCase(Locale.ROOT);
    if (RESTRICTED_ACCOUNTS.contains(account) && !(membership && direct)) return null;
    return new Completion(chain,network,bridge,direct);
  }

  private static PriorityHunt.Match match(Scope scope, Asset asset, Completion completion) {
    var chain = completion.chain;
    var login = chain.login.event;
    var network = completion.network;
    var evidence = new ArrayList<PriorityHunt.Evidence>();
    for (var failure : chain.login.failures) evidence.add(proof(scope,failure,"로그인 인증 실패","DIRECT"));
    evidence.add(proof(scope,login,"같은 계정의 로그인 성공","DIRECT"));
    boolean membership = chain.privilege.kind.equals(MEMBERSHIP);
    boolean privilegeLinked = membership || !login.session.isEmpty() && login.session.equals(chain.privilege.session);
    String privilege = switch (chain.privilege.kind) {
      case MEMBERSHIP -> "로그인 계정의 SID가 관리자 그룹 구성원으로 추가됨 (Windows "
          + value(chain.privilege.row,"event_code") + " · " + value(chain.privilege.row,"group_sid") + ")";
      case "auth.privilege.assigned" -> "로그온 세션에 특수 권한 할당 (Windows 4672)";
      default -> "호출 계정이 root로 sudo 실행";
    };
    evidence.add(proof(scope,chain.privilege,privilege,privilegeLinked ? "DIRECT" : "CONTEXT"));
    if (completion.process != null) evidence.add(proof(scope,completion.process,"로그온 세션과 네트워크 이벤트의 프로세스 GUID 일치","DIRECT"));
    evidence.add(proof(scope,network, "외부 연결 · " + value(network.row,"dst_ip") + " [" + port(network.row.get("dst_port")) + "]",
        completion.direct ? "DIRECT" : "CONTEXT"));
    evidence.sort(Comparator.comparing(PriorityHunt.Evidence::at).thenComparing(PriorityHunt.Evidence::id));
    var reasons = new ArrayList<String>();
    reasons.add("같은 Agent와 계정에서 10분 이내에 서로 다른 인증 실패 5건을 관측한 뒤 로그인이 성공했습니다.");
    reasons.add(privilege + " 이후 30분 탐지 구간 안에서 외부 연결을 관측했습니다.");
    if (completion.direct) reasons.add("로그인 세션 식별자로 외부 연결을 대조했습니다.");
    var gaps = new ArrayList<String>();
    if (!completion.direct) gaps.add("외부 연결을 로그인 세션에 직접 연결할 식별 근거가 부족합니다. 같은 호스트의 후속 관측입니다.");
    if (chain.privilege.kind.equals("auth.privilege.assigned")) gaps.add("4672는 로그인 때 부여한 권한을 나타냅니다. 기존 권한 대비 변경 여부는 확인되지 않았습니다.");
    if (membership) gaps.add("그룹 구성원 추가는 계정 SID로 확인했습니다. 기존 로그인 세션의 권한 토큰 갱신 여부는 확인되지 않았습니다.");
    String key = HuntWorkspace.hash(String.join("\0","account-sequence-v1", scope.source, scope.asset, login.principal,
        login.id, login.at.toString()));
    var ids = evidence.stream().map(e -> eventFlowId("AGENT",e.kind(),e.source(),e.id(),e.at(),scope.asset)).toList();
    return new PriorityHunt.Match(key, "인증 실패 후 로그인·권한 이벤트 및 외부 연결", asset.assetUid(), asset.name(),
        value(network.row,"src_ip"),value(network.row,"dst_ip"),scope.source,completion.direct ? "P1" : "P2",
        completion.direct ? "HIGH" : "MEDIUM",chain.login.failures.getFirst().at,network.at,
        evidence.size(),reasons,gaps,evidence,ids,"ACCOUNT_SEQUENCE","account",login.principal,"CONFIRMED",List.of());
  }

  private static PriorityHunt.Evidence proof(Scope scope, Event e, String summary, String relation) {
    return new PriorityHunt.Evidence(e.id,scope.source,e.kind,e.at,summary,relation,eventOrigin(scope.source,e.id,e.at));
  }
}
