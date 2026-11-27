package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.castrelyx.manager.asset.Asset;
import org.castrelyx.manager.asset.AssetType;
import org.junit.jupiter.api.Test;

class PriorityHuntIndicatorDetectorTest {
  private static final Instant EVENT = Instant.parse("2026-11-21T04:00:00Z");
  private static final Instant AS_OF = EVENT.plusSeconds(7200);
  private static final String SHA256 = "ab".repeat(32);
  private static final String DOMAIN = "xn--bcher-kva.example";
  private static final String IP = "93.184.216.34";

  @Test
  void structuredDnsAndTlsMatchExactlyAcrossIdnaCaseAndFinalDot() {
    var dns = row("dns", "SECURITY_ROUTER", "wire", "zeek.dns", EVENT,
        Map.of("dns_query", "Bücher.Example.", "src_ip", "10.20.30.40"));
    var tls = row("tls", "SECURITY_ROUTER", "wire", "zeek.ssl", EVENT.plusSeconds(60),
        Map.of("tls_server_name", "XN--BCHER-KVA.EXAMPLE", "src_ip", "10.20.30.40"));
    var suffix = row("suffix", "SECURITY_ROUTER", "wire", "zeek.dns", EVENT,
        Map.of("dns_query", "sub.bücher.example", "src_ip", "10.20.30.40"));
    var fake = row("fake", "AGENT", "a", "system.log", EVENT, Map.of("dns_query", DOMAIN, "message", DOMAIN));

    var matches = matches(List.of(fake, tls, suffix, dns), List.of(indicator("domain", DOMAIN)));

    assertThat(matches).singleElement().satisfies(match -> {
      assertThat(match.priority()).isEqualTo("P2");
      assertThat(match.subjectType()).isEqualTo("domain");
      assertThat(match.subject()).isEqualTo(DOMAIN);
      assertThat(match.flowCount()).isEqualTo(2);
      assertThat(match.evidence()).extracting(PriorityHunt.Evidence::kind)
          .contains("indicator.domain", "zeek.dns", "zeek.ssl");
    });
  }

  @Test
  void transitionalIdnaDoesNotConflateDnsNamesWithDistinctAsciiEncodings() {
    var ambiguousLiteral = row("deviation", "SECURITY_ROUTER", "wire", "zeek.dns", EVENT,
        Map.of("dns_query", "faß.example", "src_ip", "10.20.30.40"));
    var normalizedWire = row("ace", "SECURITY_ROUTER", "wire", "zeek.dns", EVENT,
        Map.of("dns_query", "XN--FA-HIA.EXAMPLE.", "src_ip", "10.20.30.40"));

    assertThat(matches(List.of(ambiguousLiteral), List.of(indicator("domain", "fass.example")))).isEmpty();
    assertThat(matches(List.of(normalizedWire), List.of(indicator("domain", "xn--fa-hia.example"))))
        .singleElement().satisfies(match -> assertThat(match.subject()).isEqualTo("xn--fa-hia.example"));
  }

  @Test
  void fileHashRequiresAHashObservationOrExecutionEventWithStructuredSha256() {
    var execution = row("start", "AGENT", "a", "process.start", EVENT,
        Map.of("observed_asset_uid", "asset-a", "observed_sha256", SHA256.toUpperCase(java.util.Locale.ROOT)));
    var artifact = row("hash", "AGENT", "a", "file.hash", EVENT.plusSeconds(1),
        Map.of("observed_asset_uid", "asset-a", "observed_sha256", SHA256));
    var message = row("message", "AGENT", "a", "file.hash", EVENT, Map.of("message", SHA256, "file_hash", SHA256));
    var wrongKind = row("generic", "AGENT", "a", "file.create", EVENT, Map.of("observed_sha256", SHA256));
    var prefixed = row("multi", "AGENT", "a", "process.start", EVENT,
        Map.of("observed_sha256", "MD5=whatever,SHA256=" + SHA256));

    var matches = matches(List.of(execution, artifact, message, wrongKind, prefixed), List.of(indicator("sha256", SHA256)));

    assertThat(matches).singleElement().satisfies(match -> {
      assertThat(match.assetUid()).isEqualTo("asset-a");
      assertThat(match.attribution()).isEqualTo("CONFIRMED");
      assertThat(match.flowCount()).isEqualTo(2);
      assertThat(match.evidence()).filteredOn(e -> e.kind().equals("file.hash"))
          .allSatisfy(e -> assertThat(e.summary()).doesNotContain("실행"));
    });
  }

  @Test
  void optionalHttpHostPortDoesNotWeakenExactDomainMatching() {
    var host = row("host", "SECURITY_ROUTER", "wire", "zeek.http", EVENT,
        Map.of("http_host", "Bücher.Example.:8443", "src_ip", "10.20.30.40"));
    var uri = row("uri", "SECURITY_ROUTER", "wire", "zeek.http", EVENT,
        Map.of("http_host", "https://" + DOMAIN + ":8443/", "src_ip", "10.20.30.40"));
    var overloadedDns = row("wrong-field", "SECURITY_ROUTER", "wire", "zeek.dns", EVENT,
        Map.of("dns_query", DOMAIN + ":8443", "src_ip", "10.20.30.40"));

    assertThat(matches(List.of(host, uri, overloadedDns), List.of(indicator("domain", DOMAIN))))
        .singleElement().satisfies(match -> assertThat(match.evidence()).extracting(PriorityHunt.Evidence::id)
            .contains("host").doesNotContain("uri", "wrong-field"));
  }

  @Test
  void retainsIndependentMatchingIntelSourcesAndTheirValidity() {
    var dns = row("dns", "SECURITY_ROUTER", "wire", "zeek.dns", EVENT,
        Map.of("dns_query", DOMAIN, "src_ip", "10.20.30.40"));
    var bound = indicator("domain", DOMAIN);
    var open = new PriorityHunt.Indicator("other", DOMAIN, "stix:other.example", 45,
        EVENT.minusSeconds(100), null, null, "domain");

    assertThat(matches(List.of(dns), List.of(bound, open))).singleElement().satisfies(match -> {
      assertThat(match.flowCount()).isOne();
      assertThat(match.reasons()).anySatisfy(reason -> assertThat(reason).contains("소급"));
      var intel = match.evidence().stream().filter(e -> e.kind().equals("indicator.domain")).toList();
      assertThat(intel).extracting(PriorityHunt.Evidence::source).containsExactly("SOC", "stix:other.example");
      assertThat(intel.getFirst().at()).isEqualTo(bound.learnedAt());
      assertThat(intel.getFirst().summary()).contains(EVENT.toString(), bound.expiresAt().toString());
      assertThat(intel.getLast().summary()).contains("유효 시작 미지정", "만료 미지정");
    });
  }

  @Test
  void eligibilityUsesEventTimeAndStableSeparationByAssetSourceAndEpisode() {
    var early = row("too-early", "AGENT", "a", "process.dns", EVENT.minusSeconds(1),
        Map.of("observed_asset_uid", "asset-a", "dns_query", DOMAIN));
    var a = row("raw-id", "AGENT", "a", "process.dns", EVENT,
        Map.of("observed_asset_uid", "asset-a", "dns_query", DOMAIN));
    var aLater = row("raw-id", "AGENT", "a", "process.dns", EVENT.plusSeconds(1860),
        Map.of("observed_asset_uid", "asset-a", "dns_query", DOMAIN));
    var b = row("raw-id", "AGENT", "b", "process.dns", EVENT,
        Map.of("observed_asset_uid", "asset-b", "dns_query", DOMAIN));
    var untrusted = row("spoof", "AGENT", "a", "process.dns", EVENT,
        Map.of("observed_asset_uid", "asset-b", "dns_query", DOMAIN));
    var future = row("future", "AGENT", "a", "process.dns", AS_OF.plusSeconds(1), Map.of("dns_query", DOMAIN));

    var matches = matches(List.of(future, aLater, early, b, untrusted, a, a), List.of(indicator("domain", DOMAIN)));

    assertThat(matches).hasSize(4).allSatisfy(m -> assertThat(m.flowCount()).isEqualTo(1));
    assertThat(matches).extracting(PriorityHunt.Match::assetUid).containsExactlyInAnyOrder("asset-a", "asset-a", "asset-b", null);
    assertThat(matches).filteredOn(m -> "asset-a".equals(m.assetUid()))
        .flatExtracting(PriorityHunt.Match::evidence).filteredOn(e -> e.id().equals("raw-id"))
        .extracting(PriorityHunt.Evidence::originId).doesNotHaveDuplicates().hasSize(2);
  }

  @Test
  void oneEstablishedOutboundWireEventYieldsThePeriodicIncidentKeyWithoutRequiringPeriodicity() {
    var tuple = Map.<String, Object>of("src_ip", "10.20.30.40", "src_port", 42100, "dst_ip", IP,
        "dst_port", 443, "protocol", "TCP", "connection_state", "SF", "local_orig", true, "local_resp", false);
    var wire = row("wire", "SECURITY_ROUTER", "sensor", "zeek.conn", EVENT, tuple);
    var attempt = new LinkedHashMap<>(wire);
    attempt.put("id", "attempt");
    attempt.put("connection_state", "S0");
    var inbound = new LinkedHashMap<>(wire);
    inbound.put("id", "inbound");
    inbound.put("local_orig", false);

    var matches = matches(List.of(wire, attempt, inbound), List.of(indicator("ip", IP)));

    assertThat(matches).singleElement().satisfies(match -> {
      assertThat(match.groupKey()).isEqualTo(HuntWorkspace.hash(String.join("\0", "priority-ip-v1",
          "sensor", "10.20.30.40", IP, "443", "tcp")));
      assertThat(match.flowCount()).isEqualTo(1);
      assertThat(match.evidence()).extracting(PriorityHunt.Evidence::id).contains("wire").doesNotContain("attempt", "inbound");
    });
  }

  @Test
  void outboundProcessSightingRequiresInitiatedAndUsesExclusiveBindingAtEventTime() {
    var previous = row("previous", "AGENT", "a", "process.network", EVENT.minusSeconds(1),
        Map.of("observed_asset_uid", "asset-a", "dst_ip", IP, "initiated", true));
    var atReassignment = row("new-owner", "AGENT", "a", "process.network", EVENT,
        Map.of("observed_asset_uid", "asset-b", "dst_ip", IP, "initiated", true));
    var incoming = row("incoming", "AGENT", "a", "process.network", EVENT,
        Map.of("observed_asset_uid", "asset-b", "dst_ip", IP, "initiated", false));
    var unproven = row("unproven", "AGENT", "a", "process.network", EVENT,
        Map.of("observed_asset_uid", "asset-b", "dst_ip", IP));
    var refused = row("refused", "AGENT", "a", "process.network", EVENT,
        Map.of("observed_asset_uid", "asset-b", "dst_ip", IP, "initiated", true, "connection_state", "REJ"));
    var ioc = new PriorityHunt.Indicator("ioc-ip", IP, "SOC", 87, EVENT.plusSeconds(600), null, null);
    var matches = PriorityHuntIndicatorDetector.correlate(List.of(previous, atReassignment, incoming, unproven, refused),
        List.of(ioc), List.of(asset("asset-a"), asset("asset-b")),
        List.of(new PriorityHunt.Binding("a", "asset-a", EVENT.minusSeconds(600), EVENT),
            new PriorityHunt.Binding("a", "asset-b", EVENT)), AS_OF);

    assertThat(matches).extracting(PriorityHunt.Match::assetUid).containsExactly("asset-b", "asset-a");
    assertThat(matches).flatExtracting(PriorityHunt.Match::evidence).extracting(PriorityHunt.Evidence::id)
        .doesNotContain("incoming", "unproven", "refused");
  }

  @Test
  void laterBindingEvidenceRefinesTheSameObservedEndpointGroup() {
    var dns = row("dns", "AGENT", "a", "process.dns", EVENT,
        Map.of("observed_asset_uid", "asset-a", "dns_query", DOMAIN));
    var active = List.of(indicator("domain", DOMAIN));
    var unknown = PriorityHuntIndicatorDetector.correlate(List.of(dns), active,
        List.of(asset("asset-a")), List.of(), AS_OF).getFirst();
    var confirmed = matches(List.of(dns), active).getFirst();

    assertThat(unknown.attribution()).isEqualTo("UNKNOWN");
    assertThat(confirmed.attribution()).isEqualTo("CONFIRMED");
    assertThat(unknown.groupKey()).isEqualTo(confirmed.groupKey());
    assertThat(unknown.flowIds()).isEqualTo(confirmed.flowIds());
  }

  private static PriorityHunt.Indicator indicator(String type, String value) {
    return new PriorityHunt.Indicator("ioc-" + type, value, "SOC", 87, EVENT.plusSeconds(3600), EVENT,
        AS_OF.plusSeconds(60), type);
  }

  private static Map<String, Object> row(String id, String type, String source, String event,
      Instant at, Map<String, Object> fields) {
    Map<String, Object> row = new LinkedHashMap<>(fields);
    row.put("id", id);
    row.put("source_type", type);
    row.put("source_id", source);
    row.put("event_type", event);
    row.put("at", at.toString());
    return row;
  }

  private static List<PriorityHunt.Match> matches(List<Map<String, Object>> rows, List<PriorityHunt.Indicator> indicators) {
    return PriorityHuntIndicatorDetector.correlate(rows, indicators,
        List.of(asset("asset-a"), asset("asset-b")),
        List.of(new PriorityHunt.Binding("a", "asset-a", EVENT.minusSeconds(600)),
            new PriorityHunt.Binding("b", "asset-b", EVENT.minusSeconds(600))), AS_OF);
  }

  private static Asset asset(String id) {
    return new Asset(1, id, id, AssetType.WINDOWS_HOST, null, null, null, "ACTIVE", EVENT, EVENT);
  }
}
