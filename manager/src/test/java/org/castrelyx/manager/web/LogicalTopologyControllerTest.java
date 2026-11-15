package org.castrelyx.manager.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import org.castrelyx.manager.config.ManagerProperties;
import org.castrelyx.manager.telemetry.ClickHouseClient;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

class LogicalTopologyControllerTest {
  @Test
  void queriesObservedZeekIntervalsAndKeepsAsusDropPacketsInTheirOwnSource() throws Exception {
    var builder = RestClient.builder();
    var storage = MockRestServiceServer.bindTo(builder).build();
    storage.expect(request -> assertThat(query(request.getURI().getRawQuery()))
        .contains("castrelyx.castrelyx_router_events", "item_type = 'zeek.conn'", "endMs >= lower_ms", "LIMIT 1 BY observer, event_id"))
        .andRespond(withSuccess("""
            {"startMs":1794639000000,"endMs":1794639005000,"sourceIp":"192.0.2.10","destinationIp":"198.51.100.4","protocol":"tcp","sourceLocal":true,"destinationLocal":false,"state":"SF"}
            """, MediaType.TEXT_PLAIN));
    storage.expect(request -> assertThat(query(request.getURI().getRawQuery()))
        .contains("castrelyx.manager_events", "source_type = 'SYSLOG'", "'asuswrt'", "^DROP[[:space:]]"))
        .andRespond(withSuccess("""
            {"startMs":1794639000000,"endMs":1794639000000,"sourceIp":"198.51.100.4","destinationIp":"203.0.113.3","protocol":"udp","state":"DROP"}
            """, MediaType.TEXT_PLAIN));
    var client = new ClickHouseClient(new ManagerProperties("test", "http://localhost",
        new ManagerProperties.ClickHouse("http://localhost:18123", "castrelyx", "default", "", "unused")), builder);
    var mvc = MockMvcBuilders.standaloneSetup(new LogicalTopologyController(client)).build();

    mvc.perform(get("/api/topology/logical"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.source").value("zeek"))
        .andExpect(jsonPath("$.records[0].sourceLocal").value(true))
        .andExpect(jsonPath("$.records[0].destinationIp").value("198.51.100.4"));
    mvc.perform(get("/api/topology/logical").param("source", "asus"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.source").value("asus"))
        .andExpect(jsonPath("$.records[0].state").value("DROP"));
    mvc.perform(get("/api/topology/logical").param("source", "invalid")).andExpect(status().isBadRequest());
    storage.verify();
  }

  @Test
  void combinesZeekAndAsusHistoryWithSeparateOriginAndCoverage() throws Exception {
    var builder = RestClient.builder();
    var storage = MockRestServiceServer.bindTo(builder).build();
    storage.expect(request -> assertThat(query(request.getURI().getRawQuery())).contains("item_type = 'zeek.conn'"))
        .andRespond(withSuccess("""
            {"startMs":1794639000000,"endMs":1794639005000,"sourceIp":"192.0.2.10","destinationIp":"198.51.100.4"}
            """, MediaType.TEXT_PLAIN));
    storage.expect(request -> assertThat(query(request.getURI().getRawQuery()))
        .contains("manager_asuswrt_connection_snapshots", "countDistinct(observed_at) AS samples"))
        .andRespond(withSuccess("""
            {"samples":4,"firstMs":1794638900000,"lastMs":1794639010000}
            """, MediaType.TEXT_PLAIN));
    storage.expect(request -> assertThat(query(request.getURI().getRawQuery()))
        .contains("GROUP BY source_id, flowId", "countDistinct(observed_at) AS observations"))
        .andRespond(withSuccess("""
            {"startMs":1794639000000,"endMs":1794639010000,"sourceIp":"192.0.2.10","destinationIp":"198.51.100.4","observations":4}
            """, MediaType.TEXT_PLAIN));
    var client = new ClickHouseClient(new ManagerProperties("test", "http://localhost",
        new ManagerProperties.ClickHouse("http://localhost:18123", "castrelyx", "default", "", "unused")), builder);
    var mvc = MockMvcBuilders.standaloneSetup(new LogicalTopologyController(client)).build();

    mvc.perform(get("/api/topology/logical").param("source", "combined"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.source").value("combined"))
        .andExpect(jsonPath("$.records[0].captureSource").value("connections"))
        .andExpect(jsonPath("$.records[0].observations").value(4))
        .andExpect(jsonPath("$.records[1].captureSource").value("zeek"))
        .andExpect(jsonPath("$.asusCoverage.samples").value(4));
    storage.verify();
  }

  private static String query(String raw) {
    return URLDecoder.decode(raw, StandardCharsets.UTF_8);
  }
}
