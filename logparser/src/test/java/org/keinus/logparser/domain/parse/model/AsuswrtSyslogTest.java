package org.keinus.logparser.domain.parse.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.keinus.logparser.domain.model.LogEvent;
import org.keinus.logparser.domain.transformation.service.*;
import org.keinus.logparser.infrastructure.persistence.repository.MappingRepository;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AsuswrtSyslogTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private LogEvent parse(String raw) {
        var parser = new RFC3164SyslogParser();
        parser.init("{\"format\":\"asuswrt\",\"hostname\":\"TUF-AX5400\"}");
        var event = new LogEvent(raw, "192.168.50.1", "asus-syslog");
        event.setTimestamp(Instant.parse("2026-10-31T03:00:00Z"));
        assertThat(parser.parse(event)).isTrue();
        return event;
    }
    @Test
    void hostnameLessMultiwordTagCannotOverrideSender() throws Exception {
        var event = parse("<28>Oct 31 12:00:00 WAN Connection: source_id=other asset_uid=wrong WAN disconnected");
        assertThat(event.getFields()).containsEntry("syslog_TAG", "WAN Connection")
                .containsEntry("syslog_SEVERITY_TEXT", "WARNING").doesNotContainKeys("source_id", "asset_uid");
        var service = new StructuredTransformService(mock(MappingRepository.class), new ConditionEvaluator(),
                new StructuredEventSerializer(json), new TelemetryTransformService(
                new TelemetryAssetBindings(Map.of("192.168.50.1", "asus-router"))));
        var result = service.transform(event).getTelemetry();
        assertThat(result.events()).hasSize(1);
        var row = result.events().getFirst();
        assertThat(row).containsEntry("source_type", "SYSLOG").containsEntry("source_id", "192.168.50.1")
                .containsEntry("asset_uid", "asus-router").containsEntry("severity", "WARNING")
                .containsEntry("observed_at", "2026-10-31 03:00:00.000");
        var body = json.readTree(row.get("event_json").toString());
        assertThat(body.path("message").asText()).contains("WAN disconnected");
        assertThat(body.path("device_timestamp").asText()).isEqualTo("Oct 31 12:00:00");
        assertThat(body.path("authenticated").asBoolean()).isFalse();
        assertThat(Instant.parse(body.path("stored_at").asText())).isBeforeOrEqualTo(Instant.now());
    }
    @Test
    void configuredHostnameAndPriorityAreOptional() {
        var event = parse("Oct 31 12:00:00 TUF-AX5400 dnsmasq-dhcp[123]: DHCPACK(br0) 192.168.50.113");
        assertThat(event.getFields()).containsEntry("syslog_HOST", "TUF-AX5400")
                .containsEntry("syslog_TAG", "dnsmasq-dhcp[123]").containsEntry("syslog_SEVERITY_TEXT", "INFO");
    }
    @Test
    void unknownFormatsAndInvalidPrioritiesArePreserved() {
        for (String raw : new String[]{"firmware-specific message", "<999>May 5 00:00:01 kernel: starting"}) {
            assertThat(parse(raw).getFields()).containsEntry("syslog_MESSAGE", raw)
                    .containsEntry("syslog_DECODE_ERRORS", "true").containsEntry("syslog_raw", raw);
        }
    }
}
