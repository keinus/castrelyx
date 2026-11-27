package org.castrelyx.manager.hunt.v2;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;
import java.net.IDN;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** Typed organization-shared indicators and an optional operator-configured STIX snapshot. */
@Component
public class PriorityHuntIntel {
  static final int WORKSPACE_LIMIT = 1_000;
  static final int FEED_OBJECT_LIMIT = 10_000;
  private static final int LOCAL_BODY_LIMIT = 8 * 1024;
  private static final int FEED_BODY_LIMIT = 8 * 1024 * 1024;
  private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration RECEIPT_REFRESH = Duration.ofDays(1);
  private static final Duration RECEIPT_RETENTION = Duration.ofDays(30);
  private static final int RECEIPT_BATCH = 200;
  private static final List<String> WORKSPACE_TYPES = List.of("ip", "domain", "sha256");
  private static final Pattern STIX_UUID =
      Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
  private static final Pattern EXACT_MATCH = Pattern.compile(
      "\\s*\\[\\s*(?:(ipv[46]-addr|domain-name):(?:value|'value')"
          + "|(file):(?:hashes|'hashes')\\s*\\.\\s*(?:SHA-256|'SHA-256'))\\s*=\\s*'([^']*)'\\s*\\]\\s*",
      Pattern.UNICODE_CHARACTER_CLASS);
  private static final Pattern IPV4 = Pattern.compile("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}");
  private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]{2,45}");
  private static final Pattern SHA256 = Pattern.compile("[0-9A-Fa-f]{64}");
  private static final Pattern ETAG = Pattern.compile("(?:W/)?\"[!#-~]*\"");
  private static final PriorityHunt.Intel EMPTY = new PriorityHunt.Intel(List.of(), false, "");

  private final JdbcTemplate db;
  private final ObjectReader json;
  private final URI endpoint;
  private final String feedKey;
  private final HttpClient http;
  private final PriorityFeedState state;
  private final NamedParameterJdbcTemplate receiptDb;
  private Map<String, Instant> receiptTimes = Map.of();
  private Instant lastReceiptRefresh;

  @Autowired
  public PriorityHuntIntel(
      JdbcTemplate db, ObjectMapper json, @Value("${manager.hunt.intel-feed-url:}") String feedUrl,
      PriorityFeedState state) {
    this(db, json, feedUrl, feedUrl.isBlank() ? null : HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(), state);
  }

  PriorityHuntIntel(JdbcTemplate db, ObjectMapper json, String feedUrl, HttpClient http, PriorityFeedState state) {
    this.db = db;
    this.json = json.reader().with(
        DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    this.endpoint = endpoint(feedUrl);
    this.feedKey = feedUrl.isBlank() ? null : HuntWorkspace.hash(endpoint == null ? feedUrl.strip() : endpoint.toASCIIString());
    this.http = http;
    this.state = state;
    this.receiptDb = new NamedParameterJdbcTemplate(db);
  }

  boolean configured() { return feedKey != null; }

  String sourceKey() { return feedKey; }

  public PriorityHunt.Intel load(Instant at) {
    PriorityHunt.Intel local = workspace();
    PriorityHunt.Intel remote = EMPTY;
    if (configured()) {
      try { remote = state.current(feedKey, at); }
      catch (DataAccessException failure) { remote = unavailable("STIX 피드의 수신 상태를 읽지 못했습니다."); }
    }
    var active = new ArrayList<PriorityHunt.Indicator>();
    for (PriorityHunt.Intel snapshot : List.of(local, remote)) {
      snapshot.indicators().stream().filter(indicator -> activeAt(indicator, at)).forEach(active::add);
    }
    return new PriorityHunt.Intel(List.copyOf(active), local.partial() || remote.partial(),
        String.join(" ", local.message(), remote.message()).strip());
  }

  private static boolean activeAt(PriorityHunt.Indicator indicator, Instant at) {
    return !indicator.learnedAt().isAfter(at)
        && (indicator.validFrom() == null || !indicator.validFrom().isAfter(at))
        && (indicator.expiresAt() == null || indicator.expiresAt().isAfter(at));
  }

  private PriorityHunt.Intel workspace() {
    try {
      boolean partial = false;
      var indicators = new ArrayList<PriorityHunt.Indicator>();
      for (String type : WORKSPACE_TYPES) {
        // Separate caps preserve coverage of each type. The JSON parse confirms the top-level key.
        List<LocalRow> rows = db.query("""
            select id,left(body_json, ?) as body,updated_at from hunt_resources
            where shared=true and kind='indicator' and body_json regexp ?
            order by updated_at desc,id limit ?
            """, (rs, index) -> new LocalRow(rs.getString("id"), rs.getString("body"),
                rs.getTimestamp("updated_at").toInstant()), LOCAL_BODY_LIMIT + 1,
            "\"type\"[ \t\r\n]*:[ \t\r\n]*\"" + type + "\"", WORKSPACE_LIMIT + 1);
        partial |= rows.size() > WORKSPACE_LIMIT;
        for (LocalRow row : rows.subList(0, Math.min(rows.size(), WORKSPACE_LIMIT))) {
          try {
            PriorityHunt.Indicator indicator = workspaceIndicator(row, type);
            if (indicator != null) indicators.add(indicator);
          } catch (IOException | IllegalArgumentException | DateTimeException e) {
            partial = true;
          }
        }
      }
      return new PriorityHunt.Intel(List.copyOf(indicators), partial,
          partial ? "조직 공유 IOC 중 일부를 읽지 못했습니다." : "");
    } catch (DataAccessException e) {
      return unavailable("조직 공유 IOC를 읽지 못했습니다.");
    }
  }

  private PriorityHunt.Indicator workspaceIndicator(LocalRow row, String type) throws IOException {
    if (row.body().length() > LOCAL_BODY_LIMIT) throw new IllegalArgumentException();
    JsonNode body = json.readTree(row.body());
    if (!type.equals(requiredText(body, "type")) || !optionalBoolean(body, "enabled", true)
        || optionalBoolean(body, "revoked", false)) return null;
    Instant expires = Instant.parse(requiredText(body, "expiresAt"));
    Instant validFrom = optionalInstant(body, "validFrom");
    validateInterval(validFrom, expires);
    String source = requiredText(body, "source");
    JsonNode confidence = body.path("confidence");
    if (source.length() > 240 || !confidence.isNumber()
        || confidence.doubleValue() < 0 || confidence.doubleValue() > 100)
      throw new IllegalArgumentException();
    return new PriorityHunt.Indicator("local:" + row.id(), canonical(type, requiredText(body, "value")),
        source, confidence.intValue(), row.updatedAt(), validFrom, expires, type);
  }

  record Refresh(boolean success, boolean unchanged, PriorityHunt.Intel snapshot,
                 String etag, String lastModified, String message) {
    static Refresh failed(String message) { return new Refresh(false, false, null, null, null, message); }
  }

  synchronized Refresh refresh(Instant at, String etag, String lastModified, boolean hasSnapshot) {
    if (endpoint == null) return Refresh.failed("STIX 피드에는 유효한 HTTPS URL이 필요합니다.");
    try {
      var request = HttpRequest.newBuilder(endpoint)
          .timeout(FETCH_TIMEOUT)
          .header("Accept", "application/stix+json, application/json")
          .header("Cache-Control", "no-cache");
      String priorTag = hasSnapshot ? entityTag(etag) : null;
      String priorModified = hasSnapshot ? httpDate(lastModified) : null;
      if (priorTag != null) request.header("If-None-Match", priorTag);
      if (priorModified != null) request.header("If-Modified-Since", priorModified);
      HttpResponse<byte[]> response = fetch(request.GET().build());
      if (response.statusCode() != 200 && response.statusCode() != 304)
        return Refresh.failed("STIX 피드를 갱신하지 못했습니다 (HTTP " + response.statusCode() + ").");
      String rawTag = response.headers().firstValue("ETag").orElse(null);
      String tag = entityTag(rawTag);
      String modified = httpDate(response.headers().firstValue("Last-Modified").orElse(null));
      if (response.statusCode() == 304) {
        // An unconditional 304 or a different entity tag cannot validate the stored representation.
        if (!revalidates(priorTag, priorModified, rawTag, tag, modified))
          return Refresh.failed("STIX 피드의 조건부 응답이 저장된 판본과 일치하지 않습니다.");
        return new Refresh(true, true, null, tag == null ? priorTag : tag,
            modified == null ? priorModified : modified, "");
      }
      PriorityHunt.Intel snapshot = withReceipts(parseBundle(response.body()), at);
      return new Refresh(true, false, snapshot, tag, modified, "");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Refresh.failed("STIX 피드 갱신이 중단되었습니다.");
    } catch (IOException | IllegalArgumentException | DateTimeException e) {
      return Refresh.failed("STIX 피드의 형식이나 내용을 읽지 못했습니다.");
    } catch (ExecutionException | TimeoutException e) {
      return Refresh.failed("STIX 피드를 갱신하지 못했습니다.");
    } catch (DataAccessException e) {
      return Refresh.failed("STIX 지표의 수신 시각을 저장하지 못했습니다.");
    }
  }

  private static String entityTag(String value) {
    if (value == null || value.length() > 512) return null;
    String tag = value.trim();
    return ETAG.matcher(tag).matches() ? tag : null;
  }

  private static String weakTag(String tag) { return tag.startsWith("W/") ? tag.substring(2) : tag; }

  private static boolean revalidates(String priorTag, String priorModified, String rawTag, String tag, String modified) {
    if (rawTag != null && tag == null) return false;
    if (priorTag != null) return tag == null || weakTag(priorTag).equals(weakTag(tag));
    if (priorModified == null) return false;
    return modified == null || !ZonedDateTime.parse(modified, DateTimeFormatter.RFC_1123_DATE_TIME)
        .isAfter(ZonedDateTime.parse(priorModified, DateTimeFormatter.RFC_1123_DATE_TIME));
  }

  private static String httpDate(String value) {
    if (value == null || value.length() > 128) return null;
    String date = value.trim();
    try {
      ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME);
      return date;
    } catch (DateTimeException invalid) { return null; }
  }

  private HttpResponse<byte[]> fetch(HttpRequest request)
      throws InterruptedException, ExecutionException, TimeoutException {
    var pending = http.sendAsync(request, HuntStorage.boundedBody(FEED_BODY_LIMIT));
    try {
      return pending.get(FETCH_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    } catch (InterruptedException | TimeoutException e) {
      pending.cancel(true);
      throw e;
    }
  }

  private PriorityHunt.Intel withReceipts(PriorityHunt.Intel snapshot, Instant at) {
    // The provider's version time identifies the object. The Manager's first receipt controls
    // retrospective matching and remains independent of the validity window declared by the feed.
    Map<String, PriorityHunt.Indicator> versions = new LinkedHashMap<>();
    for (PriorityHunt.Indicator indicator : snapshot.indicators()) {
      if (indicator.expiresAt() == null || indicator.expiresAt().isAfter(at)) {
        versions.put(HuntWorkspace.hash(indicator.id() + "\n" + indicator.learnedAt()), indicator);
      }
    }
    boolean refresh = lastReceiptRefresh == null || !at.isBefore(lastReceiptRefresh.plus(RECEIPT_REFRESH));
    List<String> pending = versions.keySet().stream()
        .filter(version -> refresh || !receiptTimes.containsKey(version)).toList();
    Map<String, Instant> current = new HashMap<>();
    for (String version : versions.keySet()) {
      Instant received = receiptTimes.get(version);
      if (received != null) current.put(version, received);
    }
    if (!pending.isEmpty()) recordReceipts(pending, at, current);
    if (refresh) {
      db.update("delete from hunt_priority_intel_sightings where source_id=? and last_seen_at<?",
          feedKey, Timestamp.from(at.minus(RECEIPT_RETENTION)));
      lastReceiptRefresh = at;
    }
    if (current.size() != versions.size())
      throw new DataRetrievalFailureException("Missing STIX receipt");
    receiptTimes = Map.copyOf(current);
    var indicators = new ArrayList<PriorityHunt.Indicator>();
    versions.forEach((version, indicator) -> indicators.add(new PriorityHunt.Indicator(
        indicator.id(), indicator.value(), indicator.source(), indicator.confidence(),
        current.get(version), indicator.validFrom(), indicator.expiresAt(), indicator.type())));
    return new PriorityHunt.Intel(List.copyOf(indicators), snapshot.partial(), snapshot.message());
  }

  private void recordReceipts(List<String> versions, Instant at, Map<String, Instant> current) {
    Timestamp received = Timestamp.from(at.truncatedTo(ChronoUnit.MILLIS));
    db.batchUpdate("""
        insert into hunt_priority_intel_sightings(source_id,indicator_version,first_seen_at,last_seen_at)
        values(?,?,?,?) on duplicate key update last_seen_at=greatest(last_seen_at,values(last_seen_at))
        """, versions, RECEIPT_BATCH, (statement, version) -> {
          statement.setString(1, feedKey);
          statement.setString(2, version);
          statement.setTimestamp(3, received);
          statement.setTimestamp(4, received);
        });
    for (int offset = 0; offset < versions.size(); offset += RECEIPT_BATCH) {
      List<String> batch = versions.subList(offset, Math.min(offset + RECEIPT_BATCH, versions.size()));
      receiptDb.query("""
          select indicator_version,first_seen_at from hunt_priority_intel_sightings
          where source_id=:source and indicator_version in (:versions)
          """, Map.of("source", feedKey, "versions", batch), rs -> {
            current.put(rs.getString("indicator_version"), rs.getTimestamp("first_seen_at").toInstant());
          });
    }
  }

  private PriorityHunt.Intel parseBundle(byte[] bytes) throws IOException {
    JsonNode bundle = json.readTree(bytes);
    if (bundle == null || !bundle.isObject() || !"bundle".equals(requiredText(bundle, "type")))
      throw new IllegalArgumentException();
    requireStixId(requiredText(bundle, "id"), "bundle");
    JsonNode objects = bundle.path("objects");
    if (!objects.isArray() || objects.size() > FEED_OBJECT_LIMIT) throw new IllegalArgumentException();

    Map<String, StixVersion> latest = new TreeMap<>();
    for (JsonNode object : objects) {
      String type = requiredText(object, "type");
      String id = requiredText(object, "id");
      requireStixId(id, type);
      if (!"indicator".equals(type)) continue;
      Instant modified = Instant.parse(requiredText(object, "modified"));
      latest.merge(id, new StixVersion(modified, object, false), StixVersion::latest);
    }

    var indicators = new ArrayList<PriorityHunt.Indicator>();
    for (var entry : latest.entrySet()) {
      PriorityHunt.Indicator indicator = stixIndicator(entry.getKey(), entry.getValue());
      if (indicator != null) indicators.add(indicator);
    }
    return new PriorityHunt.Intel(List.copyOf(indicators), false, "");
  }

  private PriorityHunt.Indicator stixIndicator(String id, StixVersion version) {
    if (version.conflict()) throw new IllegalArgumentException();
    JsonNode object = version.object();
    if (!"2.1".equals(requiredText(object, "spec_version"))
        || optionalBoolean(object, "revoked", false)) return null;
    Instant created = Instant.parse(requiredText(object, "created"));
    if (created.isAfter(version.modified())) throw new IllegalArgumentException();
    Instant validFrom = Instant.parse(requiredText(object, "valid_from"));
    Instant expires = optionalInstant(object, "valid_until");
    validateInterval(validFrom, expires);
    JsonNode confidence = object.path("confidence");
    if (!confidence.isMissingNode() && (!confidence.isIntegralNumber()
        || !confidence.canConvertToInt() || confidence.intValue() < 0 || confidence.intValue() > 100))
      throw new IllegalArgumentException();
    String pattern = requiredText(object, "pattern");
    if (!"stix".equals(requiredText(object, "pattern_type"))) return null;
    String patternVersion = object.has("pattern_version") ? requiredText(object, "pattern_version") : "2.1";
    if (!"2.1".equals(patternVersion) && !"2.0".equals(patternVersion)) return null;
    var match = EXACT_MATCH.matcher(pattern);
    if (!match.matches()) return null;
    String objectType = match.group(1) == null ? match.group(2) : match.group(1);
    String type = switch (objectType) {
      case "domain-name" -> "domain";
      case "file" -> "sha256";
      default -> "ip";
    };
    String value = match.group(3);
    if (type.equals("ip")) {
      boolean ipv6 = objectType.equals("ipv6-addr");
      int slash = value.indexOf('/');
      if (slash >= 0) {
        if (!value.substring(slash + 1).equals(ipv6 ? "128" : "32")) return null;
        value = value.substring(0, slash);
      }
      if (value.contains(":") != ipv6) throw new IllegalArgumentException();
    }
    return new PriorityHunt.Indicator(id, canonical(type, value), "stix:" + endpoint.getHost(),
        confidence.asInt(0), version.modified(), validFrom, expires, type);
  }

  static String canonical(String type, String value) {
    return switch (type) {
      case "ip" -> literalIp(value);
      case "domain" -> {
        if (value.length() > 1024 || requiresExplicitAce(value)) throw new IllegalArgumentException();
        String ascii = IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        if (ascii.endsWith(".")) ascii = ascii.substring(0, ascii.length() - 1);
        if (ascii.isEmpty() || ascii.length() > 253 || IPV4.matcher(ascii).matches())
          throw new IllegalArgumentException();
        yield ascii;
      }
      case "sha256" -> {
        if (!SHA256.matcher(value).matches()) throw new IllegalArgumentException();
        yield value.toLowerCase(Locale.ROOT);
      }
      default -> throw new IllegalArgumentException();
    };
  }

  static boolean requiresExplicitAce(String domain) {
    // Java IDN and ClickHouse differ on these UTS #46 deviation characters. An explicit
    // ASCII label preserves the observed DNS identity, for example xn--fa-hia for faß.
    return domain.chars().anyMatch(c -> c == '\u00df' || c == '\u1e9e' || c == '\u03c2'
        || c == '\u200c' || c == '\u200d');
  }

  static String literalIp(String value) {
    if (IPV4.matcher(value).matches()) {
      String[] parts = value.split("\\.");
      for (int n = 0; n < parts.length; n++) {
        int octet = Integer.parseInt(parts[n]);
        if (octet > 255) throw new IllegalArgumentException();
        parts[n] = Integer.toString(octet);
      }
      return String.join(".", parts);
    }
    // The colon and restricted alphabet select the JDK's IPv6 literal parser directly.
    if (!value.contains(":") || !IPV6.matcher(value).matches()) throw new IllegalArgumentException();
    try {
      return InetAddress.getByName(value).getHostAddress();
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException(e);
    }
  }

  private static String requiredText(JsonNode object, String field) {
    JsonNode value = object.path(field);
    if (!value.isTextual() || value.textValue().isBlank()) throw new IllegalArgumentException();
    return value.textValue();
  }

  private static boolean optionalBoolean(JsonNode object, String field, boolean fallback) {
    JsonNode value = object.path(field);
    if (value.isMissingNode()) return fallback;
    if (!value.isBoolean()) throw new IllegalArgumentException();
    return value.booleanValue();
  }

  private static Instant optionalInstant(JsonNode object, String field) {
    return object.has(field) ? Instant.parse(requiredText(object, field)) : null;
  }

  private static void validateInterval(Instant start, Instant end) {
    if (start != null && end != null && !end.isAfter(start)) throw new IllegalArgumentException();
  }

  private static void requireStixId(String id, String type) {
    String prefix = type + "--";
    if (!id.startsWith(prefix) || !STIX_UUID.matcher(id.substring(prefix.length())).matches())
      throw new IllegalArgumentException();
  }

  private static URI endpoint(String value) {
    try {
      var uri = URI.create(value.strip());
      return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
          && uri.getUserInfo() == null && uri.getFragment() == null ? uri : null;
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static PriorityHunt.Intel unavailable(String message) {
    return new PriorityHunt.Intel(List.of(), true, message);
  }

  private record LocalRow(String id, String body, Instant updatedAt) {}

  private record StixVersion(Instant modified, JsonNode object, boolean conflict) {
    static StixVersion latest(StixVersion first, StixVersion second) {
      int order = first.modified.compareTo(second.modified);
      if (order > 0) return first;
      if (order < 0) return second;
      if (first.object.equals(second.object)) return first;
      return new StixVersion(first.modified, first.object, true);
    }
  }
}
