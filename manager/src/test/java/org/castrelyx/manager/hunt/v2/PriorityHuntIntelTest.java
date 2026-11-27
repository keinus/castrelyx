package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class PriorityHuntIntelTest {
  private static final Instant NOW = Instant.parse("2026-11-21T06:00:00Z");
  private static final Instant LEARNED = Instant.parse("2026-11-20T06:00:00Z");
  private static final String URL = "https://intel.example.test/feed";
  private static final String ID = "indicator--8e2e2d2b-17d4-4cbf-938f-98ee46b3cd3f";
  private static final String OTHER_ID = "indicator--44298a74-ba52-4f0c-87a3-1824e67d7fad";
  private final ObjectMapper json = new ObjectMapper();
  private final HttpClient http = mock(HttpClient.class);
  private final PriorityFeedState state = mock(PriorityFeedState.class);
  private JdbcTemplate db;

  private PriorityHuntIntel intel(String url) { return new PriorityHuntIntel(db,json,url,http,state); }

  @BeforeEach
  void setUp() {
    var dataSource = new DriverManagerDataSource(
        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    db = new JdbcTemplate(dataSource);
    db.execute("""
        create table hunt_resources (
          id varchar(36) primary key, kind varchar(30), shared boolean, body_json longtext,
          version bigint, created_at timestamp(3), updated_at timestamp(3)
        )
        """);
    new ResourceDatabasePopulator(new ClassPathResource(
        "db/migration/V15__Priority_hunt_intel_sightings.sql")).execute(dataSource);
  }

  @Test
  void workspaceUsesOnlySharedEnabledUnexpiredIpResources() {
    resource("active", true, "ip", "2001:DB8::1", "2026-11-22T06:00:00Z", "");
    resource("private", false, "ip", "192.0.2.3", "2026-11-22T06:00:00Z", "");
    resource("disabled", true, "ip", "192.0.2.4", "2026-11-22T06:00:00Z", ",\"enabled\":false");
    resource("expired", true, "ip", "192.0.2.5", "2026-11-21T06:00:00Z", "");
    resource("unsupported", true, "tls_fingerprint", "ja4-fixture", "2026-11-22T06:00:00Z", "");
    var intel = intel("");

    var snapshot = intel.load(NOW);

    assertThat(snapshot.partial()).isFalse();
    assertThat(snapshot.indicators()).containsExactly(new PriorityHunt.Indicator(
        "local:active", "2001:db8:0:0:0:0:0:1", "SOC", 82, LEARNED, null,
        Instant.parse("2026-11-22T06:00:00Z")));
    assertThat(intel.load(NOW.plusSeconds(60)).indicators()).isEqualTo(snapshot.indicators());
    db.update("delete from hunt_resources where id='active'");
    assertThat(intel.load(NOW.plusSeconds(120)).indicators()).isEmpty();
    verifyNoInteractions(http);
  }

  @Test
  void newerNonIpResourcesDoNotHideWorkspaceIpIndicators() {
    resource("active", true, "ip", "192.0.2.1", "2026-11-22T06:00:00Z", "");
    db.update("""
        insert into hunt_resources
        select 'other-' || x, 'indicator', true, '{"type": "tls_fingerprint"}', 1, ?, ?
        from system_range(1, 1001)
        """, Timestamp.from(LEARNED), Timestamp.from(LEARNED.plusSeconds(30)));

    var snapshot = intel("").load(NOW);

    assertThat(snapshot.partial()).isFalse();
    assertThat(snapshot.indicators()).extracting(PriorityHunt.Indicator::value).containsExactly("192.0.2.1");
  }

  @Test
  void workspaceRetainsExactCanonicalTypesAndExcludesDisabledOrRevokedVersions() {
    resource("domain", true, "domain", "Bücher.Example.", "2026-11-22T06:00:00Z", "");
    resource("hash", true, "sha256", "AB".repeat(32), "2026-11-22T06:00:00Z", "");
    resource("revoked", true, "domain", "other.example", "2026-11-22T06:00:00Z", ",\"revoked\":true");
    resource("private", false, "sha256", "cd".repeat(32), "2026-11-22T06:00:00Z", "");

    var snapshot = intel("").load(NOW);

    assertThat(snapshot.partial()).isFalse();
    assertThat(snapshot.indicators()).extracting(i -> i.type() + ":" + i.value())
        .containsExactlyInAnyOrder("domain:xn--bcher-kva.example", "sha256:" + "ab".repeat(32));
  }

  @Test
  void repeatedHuntsOfConfiguredSourceNeverRequestTheProvider() {
    resource("active", true, "ip", "192.0.2.1", "2026-11-22T06:00:00Z", "");
    var intel = intel(URL);
    var published = new PriorityHunt.Indicator(ID,"192.0.2.2","stix:example",70,LEARNED,null,NOW.plusSeconds(60));
    when(state.current(eq(intel.sourceKey()),any())).thenReturn(new PriorityHunt.Intel(List.of(published),false,""));
    assertThat(intel.load(NOW).indicators()).extracting(PriorityHunt.Indicator::id).containsExactly("local:active",ID);
    // A new process uses the stored snapshot. Expiry still applies on each hunt.
    assertThat(intel(URL).load(NOW.plusSeconds(60)).indicators()).extracting(PriorityHunt.Indicator::id)
        .containsExactly("local:active");
    verifyNoInteractions(http);
  }

  @Test
  void stixLoadsOnlyExactDomainAndSha256ComparisonsWithIndependentValidity() {
    var domain = indicator(ID, "2026-11-20T06:00:00Z", "[domain-name:value = 'Bücher.Example.']", "");
    var sha = indicator(OTHER_ID, "2026-11-20T06:00:00Z", "[file:hashes.'SHA-256' = '" + "AB".repeat(32) + "']", "");
    var unsupported = indicator("indicator--606cba18-a464-41e3-aed7-0bde69b6ffe3", "2026-11-20T06:00:00Z",
        "[file:name = '" + "cd".repeat(32) + "']", "");
    exchange(response(200, bundle(domain + "," + sha + "," + unsupported), "\"v1\""), response(304, "", null));
    var intel = intel(URL);

    var first = intel.refresh(NOW,null,null,false);
    assertThat(first.success()).isTrue();
    var snapshot = first.snapshot();

    assertThat(snapshot.partial()).isFalse();
    assertThat(snapshot.indicators()).extracting(i -> i.type() + ":" + i.value())
        .containsExactlyInAnyOrder("domain:xn--bcher-kva.example", "sha256:" + "ab".repeat(32));
    assertThat(snapshot.indicators()).allSatisfy(i -> assertThat(i.learnedAt()).isEqualTo(NOW).isAfter(i.validFrom()));
    assertThat(intel.refresh(NOW.plusSeconds(60),first.etag(),first.lastModified(),true).unchanged()).isTrue();
  }

  @Test
  void conditionalRefreshKeepsVersionStableAndFullSnapshotsRemoveDeletedAndRevokedIds() {
    var old = indicator(ID, "2026-11-20T06:00:00Z", "[ipv4-addr:value = '192.0.2.2']", "");
    var deleted = indicator(OTHER_ID, "2026-11-20T06:00:00Z", "[ipv6-addr:value = '2001:DB8::2']", "");
    var revoked = indicator(ID, "2026-11-21T06:00:00Z", "[ipv4-addr:value = '192.0.2.2']", ",\"revoked\":true");
    exchange(response(200, bundle(old + "," + deleted), "\"v1\""), response(304, "", null),
        response(200, bundle(revoked + "," + old), "\"v2\""));
    var intel = intel(URL);

    var initial = intel.refresh(NOW,null,null,false);
    var unchanged = intel.refresh(NOW.plusSeconds(60),initial.etag(),initial.lastModified(),true);
    var removed = intel.refresh(NOW.plusSeconds(120),unchanged.etag(),unchanged.lastModified(),true);

    assertThat(initial.success()).isTrue();
    assertThat(initial.snapshot().indicators()).extracting(PriorityHunt.Indicator::value)
        .containsExactlyInAnyOrder("192.0.2.2", "2001:db8:0:0:0:0:0:2");
    assertThat(unchanged).isEqualTo(new PriorityHuntIntel.Refresh(true,true,null,"\"v1\"",null,""));
    assertThat(removed.success()).isTrue();
    assertThat(removed.snapshot().indicators()).isEmpty();
    var requests = ArgumentCaptor.forClass(HttpRequest.class);
    verify(http, times(3)).sendAsync(requests.capture(), any());
    assertThat(requests.getAllValues().get(1).headers().firstValue("If-None-Match"))
        .contains("\"v1\"");
  }

  @Test
  void failedRefreshExcludesCachedFeedAndStillReturnsWorkspaceIndicators() {
    resource("active", true, "ip", "192.0.2.1", "2026-11-22T06:00:00Z", "");
    var matching = indicator(ID, "2026-11-20T06:00:00Z", "[ipv4-addr:value = '192.0.2.2']", "");
    var first = response(200, bundle(matching), "\"v1\"");
    when(http.sendAsync(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
        .thenReturn(CompletableFuture.completedFuture(first))
        .thenReturn(CompletableFuture.failedFuture(new IOException("provider unavailable")));
    var intel = intel(URL);
    var initial = intel.refresh(NOW,null,null,false);
    when(state.current(intel.sourceKey(),NOW)).thenReturn(initial.snapshot());
    assertThat(intel.load(NOW).indicators()).hasSize(2);

    var failed = intel.refresh(NOW.plusSeconds(60),initial.etag(),initial.lastModified(),true);
    assertThat(failed.success()).isFalse();
    assertThat(failed.snapshot()).isNull();
    assertThat(failed.message()).doesNotContain("provider unavailable",URL);
    when(state.current(intel.sourceKey(),NOW.plusSeconds(60))).thenReturn(new PriorityHunt.Intel(List.of(),true,failed.message()));
    var partial = intel.load(NOW.plusSeconds(60));

    assertThat(partial.partial()).isTrue();
    assertThat(partial.indicators()).extracting(PriorityHunt.Indicator::id).containsExactly("local:active");
  }

  @Test
  void feedHonorsValidityAndIgnoresUnsupportedPatterns() {
    String pattern = "[ ipv4-addr:value = '192.0.2.2' ]";
    var late = indicator(ID, "2026-11-20T06:00:00Z", pattern,
        ",\"valid_until\":\"2026-11-21T06:01:00Z\",\"confidence\":91");
    var unsupported = indicator(OTHER_ID, "2026-11-20T06:00:00Z",
        "[ipv4-addr:value = '192.0.2.99' OR ipv4-addr:value = '192.0.2.100']", "");
    exchange(response(200, bundle(late + "," + unsupported), "\"v1\""), response(304, "", null));
    var intel = intel(URL);
    var fresh = intel.refresh(NOW,null,null,false);
    when(state.current(eq(intel.sourceKey()),any())).thenReturn(fresh.snapshot());

    var active = intel.load(NOW);
    var expired = intel.load(NOW.plusSeconds(60));

    assertThat(active.partial()).isFalse();
    assertThat(active.indicators()).containsExactly(new PriorityHunt.Indicator(
        ID, "192.0.2.2", "stix:intel.example.test", 91, NOW,
        Instant.parse("2026-11-19T06:00:00Z"), NOW.plusSeconds(60)));
    assertThat(expired.partial()).isFalse();
    assertThat(expired.indicators()).isEmpty();
  }

  @Test
  void aMalformedOrMisconfiguredFeedCannotAppearAsAHealthyEmptySnapshot() {
    String invalidUrl = "http://intel.example.test/private-token";
    var invalid = intel(invalidUrl);
    assertThat(invalid.configured()).isTrue();
    assertThat(invalid.sourceKey()).matches("[a-f0-9]{64}").isEqualTo(intel(invalidUrl).sourceKey());
    assertThat(invalid.refresh(NOW,null,null,false).success()).isFalse();
    assertThat(intel("").configured()).isFalse();
    assertThat(intel("").sourceKey()).isNull();
    verifyNoInteractions(http);
    exchange(response(200, "{\"type\":\"bundle\"}", null));
    assertThat(intel(URL).refresh(NOW,null,null,false).success()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "{", "null", "{\"type\":\"bundle\",\"id\":\"bundle--50a77dab-ccc6-439c-b142-92786c394b43\"}",
      "{\"type\":\"bundle\",\"id\":\"bundle--50a77dab-ccc6-439c-b142-92786c394b43\",\"objects\":[]}{ }",
      "{\"type\":\"bundle\",\"id\":\"bundle--50a77dab-ccc6-439c-b142-92786c394b43\",\"objects\":[{}]}"})
  void malformedOrTruncatedResponseNeverPublishesRemoteIndicatorsOrValidators(String document) {
    exchange(response(200,document,"\"rejected\""));
    var result = intel(URL).refresh(NOW,"\"last-good\"",null,true);
    assertThat(result.success()).isFalse();
    assertThat(result.snapshot()).isNull();
    assertThat(result.etag()).isNull();
    assertThat(result.message()).isNotBlank();
  }

  @Test
  void validEmptyBundleCanBeRevalidatedByLastModifiedButAnUnconditional304CannotRestoreIt() {
    String date = "Fri, 20 Nov 2026 06:00:00 GMT";
    var empty = response(200,bundle(""),null);
    when(empty.headers()).thenReturn(HttpHeaders.of(Map.of("Last-Modified",List.of(date)),(key,value) -> true));
    exchange(empty,response(304,"",null),response(304,"",null),response(304,"",null));
    var intel = intel(URL);
    var published = intel.refresh(NOW,"\"discarded\"",date,false);
    assertThat(published.success()).isTrue();
    assertThat(published.unchanged()).isFalse();
    assertThat(published.snapshot().indicators()).isEmpty();
    assertThat(published.lastModified()).isEqualTo(date);
    assertThat(intel.refresh(NOW.plusSeconds(900),null,date,true)).isEqualTo(
        new PriorityHuntIntel.Refresh(true,true,null,null,date,""));
    assertThat(intel.refresh(NOW.plusSeconds(1800),null,date,false).success()).isFalse();
    assertThat(intel.refresh(NOW.plusSeconds(2700),"*","invalid",true).success()).isFalse();
    var requests = ArgumentCaptor.forClass(HttpRequest.class);
    verify(http,times(4)).sendAsync(requests.capture(),any());
    assertThat(requests.getAllValues().getFirst().headers().firstValue("If-None-Match")).isEmpty();
    assertThat(requests.getAllValues().getFirst().headers().firstValue("If-Modified-Since")).isEmpty();
    assertThat(requests.getAllValues().get(1).headers().firstValue("If-Modified-Since")).contains(date);
    assertThat(requests.getAllValues().getLast().headers().firstValue("If-None-Match")).isEmpty();
  }

  @Test
  void dateOnly304CannotRevalidateWithANewerModificationDate() {
    String before = "Fri, 20 Nov 2026 06:00:00 GMT", after = "Sat, 21 Nov 2026 06:00:00 GMT";
    var rejected = response(304,"",null);
    when(rejected.headers()).thenReturn(HttpHeaders.of(Map.of("Last-Modified",List.of(after)),(key,value) -> true));
    exchange(rejected);
    assertThat(intel(URL).refresh(NOW,null,before,true).success()).isFalse();
  }

  @Test
  void unsupportedValidPatternIsIgnoredButMalformedIndicatorMetadataCannotValidateTheBundle() {
    String unsupported = indicator(ID,LEARNED.toString(),"[file:name = 'sample']","");
    exchange(response(200,bundle(unsupported),null),response(200,bundle(unsupported.replace("2026-11-19T06:00:00Z","invalid")),null));
    var client = intel(URL);
    assertThat(client.refresh(NOW,null,null,false).snapshot().indicators()).isEmpty();
    assertThat(client.refresh(NOW.plusSeconds(900),null,null,true).success()).isFalse();
  }

  @Test
  void feedContainsOnlyNumericAddressLiteralsAndSingletonPrefixes() {
    var named = indicator(ID, "2026-11-20T06:00:00Z", "[ipv4-addr:value = 'example.test']", "");
    var literal = indicator(OTHER_ID, "2026-11-20T06:00:00Z", "[ipv6-addr:value = '2001:DB8::2/128']", "");
    exchange(response(200, bundle(named + "," + literal), null));

    var intel = intel(URL);
    var snapshot = intel.refresh(NOW,null,null,false);

    assertThat(snapshot.success()).isFalse();
    assertThat(snapshot.snapshot()).isNull();
    assertThat(db.queryForObject("select count(*) from hunt_priority_intel_sightings",Integer.class)).isZero();
    exchange(response(200,bundle(literal),null));
    assertThat(intel.refresh(NOW,null,null,false).snapshot().indicators()).extracting(PriorityHunt.Indicator::value)
        .containsExactly("2001:db8:0:0:0:0:0:2");
  }

  @Test
  void malformedReplacementCannotRelabelTheLastGoodSnapshotAndProperConditionalRecoverySucceeds() {
    var matching = indicator(ID, "2026-11-20T06:00:00Z", "[ipv4-addr:value = '192.0.2.2']", "");
    exchange(response(200, bundle(matching), "\"v1\""), response(200, "{", "\"v2\""),
        response(304, "", "\"v2\""),response(304,"","W/\"v1\""));
    var intel = intel(URL);
    var first = intel.refresh(NOW,null,null,false);
    assertThat(first.snapshot().indicators()).hasSize(1);
    var malformed = intel.refresh(NOW.plusSeconds(60),first.etag(),null,true);
    assertThat(malformed.success()).isFalse();
    assertThat(malformed.etag()).isNull();

    assertThat(intel.refresh(NOW.plusSeconds(120),first.etag(),null,true).success()).isFalse();
    assertThat(intel.refresh(NOW.plusSeconds(180),first.etag(),null,true).unchanged()).isTrue();
  }

  @Test
  void firstManagerReceiptSurvivesRefreshAndRestartUntilTheIndicatorVersionChanges() {
    var v1 = indicator(ID, "2026-11-20T06:00:00Z", "[ipv4-addr:value = '192.0.2.2']", "");
    var v2 = indicator(ID, "2026-11-20T07:00:00Z", "[ipv4-addr:value = '192.0.2.3']", "");
    exchange(response(200, bundle(v1), null), response(200, bundle(v1), null),
        response(200, bundle(v1), null), response(200, bundle(v2), null));
    var intel = intel(URL);
    var first = intel.refresh(NOW,null,null,false).snapshot().indicators().getFirst();
    assertThat(intel.refresh(NOW.plusSeconds(60),null,null,true).snapshot().indicators()).containsExactly(first);

    var restarted = intel(URL);
    assertThat(restarted.refresh(NOW.plusSeconds(120),null,null,true).snapshot().indicators()).containsExactly(first);
    var changed = restarted.refresh(NOW.plusSeconds(180),null,null,true).snapshot().indicators().getFirst();

    assertThat(first.learnedAt()).isEqualTo(NOW).isAfter(first.validFrom());
    assertThat(changed.id()).isEqualTo(first.id());
    assertThat(changed.learnedAt()).isEqualTo(NOW.plusSeconds(180));
    assertThat(changed.validFrom()).isEqualTo(first.validFrom());
    assertThat(changed.value()).isEqualTo("192.0.2.3");
  }

  @Test
  void anotherSourcesCleanupCannotRemoveFirstReceiptsDuringLongRunsOf304() {
    String unchanged = bundle(indicator(ID,LEARNED.toString(),"[ipv4-addr:value = '192.0.2.2']",""));
    exchange(response(200,unchanged,"\"v1\""),response(304,"",null),response(200,bundle(""),null),
        response(200,unchanged,"\"v1\""));
    var firstSource = intel(URL);
    var initial = firstSource.refresh(NOW,null,null,false);
    Instant later = NOW.plusSeconds(86400L * 32);
    assertThat(firstSource.refresh(later,initial.etag(),null,true).unchanged()).isTrue();
    assertThat(intel("https://another.example.test/feed").refresh(later,null,null,false).success()).isTrue();
    var restarted = intel(URL);
    assertThat(restarted.refresh(later.plusSeconds(900),null,null,true).snapshot().indicators())
        .containsExactlyElementsOf(initial.snapshot().indicators());
  }

  private void resource(String id, boolean shared, String type, String value, String expires, String extra) {
    db.update("insert into hunt_resources values(?,'indicator',?,?,2,?,?)", id, shared,
        """
        {"type":"%s","value":"%s","source":"SOC","confidence":82,"expiresAt":"%s"%s}
        """.formatted(type, value, expires, extra), Timestamp.from(LEARNED.minusSeconds(3600)),
        Timestamp.from(LEARNED));
  }

  private static String bundle(String objects) {
    return """
        {"type":"bundle","id":"bundle--50a77dab-ccc6-439c-b142-92786c394b43","objects":[%s]}
        """.formatted(objects);
  }

  private static String indicator(String id, String modified, String pattern, String extra) {
    return """
        {"type":"indicator","spec_version":"2.1","id":"%s","created":"2026-11-19T06:00:00Z",
         "modified":"%s","pattern_type":"stix","pattern":"%s","valid_from":"2026-11-19T06:00:00Z"%s}
        """.formatted(id, modified, pattern, extra);
  }

  @SafeVarargs
  private final void exchange(HttpResponse<byte[]>... responses) {
    var queue = new java.util.ArrayDeque<>(List.of(responses));
    when(http.sendAsync(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
        .thenAnswer(ignored -> CompletableFuture.completedFuture(queue.removeFirst()));
  }

  @SuppressWarnings("unchecked")
  private static HttpResponse<byte[]> response(int status, String body, String etag) {
    HttpResponse<byte[]> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(status);
    when(response.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
    when(response.headers()).thenReturn(HttpHeaders.of(
        etag == null ? Map.of() : Map.of("ETag", List.of(etag)), (name, value) -> true));
    return response;
  }
}
