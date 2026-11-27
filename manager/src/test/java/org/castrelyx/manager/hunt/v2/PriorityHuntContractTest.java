package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class PriorityHuntContractTest {
  @Test void historicalPayloadRetainsItsMeaningAfterUpgrade() throws Exception {
    var json = new ObjectMapper().findAndRegisterModules();
    var match = json.readValue("""
        {"groupKey":"g","title":"기존 사건","assetUid":"host","destinationIp":"8.8.8.8","priority":"P1",
         "confidence":"HIGH","reasons":[],"gaps":[],"evidence":[
           {"id":"r1","source":"router","kind":"zeek.conn","at":"2026-01-01T00:00:00Z","summary":"연결"},
           {"id":"a1","source":"MANAGER_ALERT","kind":"OPERATIONAL_ALERT","at":"2026-01-01T00:00:00Z","summary":"경보"}]}
        """, PriorityHunt.Match.class);
    assertThat(match.detectionKind()).isEqualTo("IP_PERIODIC");
    assertThat(match.attribution()).isEqualTo("CONFIRMED");
    assertThat(match.subject()).isEqualTo("8.8.8.8");
    assertThat(match.evidence()).extracting(PriorityHunt.Evidence::relation).containsExactly("DIRECT","CONTEXT");
    assertThat(match.evidence().getFirst().originId()).isEqualTo("router:r1");
    var ambiguous = match.withAttribution(null, null, "AMBIGUOUS", List.of("a","b"), null, "공유 주소");
    assertThat(ambiguous.assetUid()).isNull();
    assertThat(ambiguous.priority()).isEqualTo("P2");
    assertThat(ambiguous.gaps()).contains("공유 주소");
  }

  @Test void bindingEndsAtTheReassignmentInstant() {
    Instant start = Instant.parse("2026-01-01T00:00:00Z"), end = start.plusSeconds(1200);
    var binding = new PriorityHunt.Binding("source","asset",start,end);
    assertThat(binding.applies(start)).isTrue();
    assertThat(binding.applies(end)).isFalse();
    assertThat(binding.applies(start.minusSeconds(1))).isFalse();
  }
}
