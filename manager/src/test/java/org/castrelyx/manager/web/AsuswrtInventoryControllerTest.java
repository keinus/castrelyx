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
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

class AsuswrtInventoryControllerTest {
  @Test
  void discoversRecentStructureFromUnregisteredReportersAndUpAgentInterfaces() throws Exception {
    JdbcDataSource dataSource = new JdbcDataSource();
    dataSource.setURL("jdbc:h2:mem:observed_logical_structure;DB_CLOSE_DELAY=-1");
    var jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("CREATE TABLE assets (id BIGINT, asset_uid VARCHAR, asset_type VARCHAR, management_ip VARCHAR)");
    jdbc.execute("CREATE TABLE asset_source_bindings (asset_id BIGINT, source_type VARCHAR, source_id VARCHAR)");
    RestClient.Builder builder = RestClient.builder();
    var clickHouse = MockRestServiceServer.bindTo(builder).build();
    clickHouse.expect(request -> assertThat(URLDecoder.decode(request.getURI().getRawQuery(), StandardCharsets.UTF_8))
        .contains("INTERVAL 10 MINUTE", "'routes','ipv6','wireless','dhcp'").doesNotContain("source_id IN"))
        .andRespond(withSuccess("""
            {"source_id":"collector-a","section":"ipv6","latest_at":"2026-11-21 00:00:01.000","snapshot":"{\\"addresses\\":[{\\"interface\\":\\"mesh7\\",\\"address\\":\\"fd12::1/56\\"}],\\"routes\\":[{\\"destination\\":\\"default\\",\\"gateway\\":\\"fe80::10\\",\\"interface\\":\\"mesh7\\",\\"raw\\":\\"private text\\"}],\\"neighbors\\":[{\\"address\\":\\"fd12::24\\",\\"state\\":\\"REACHABLE\\"}]}"}
            """, MediaType.TEXT_PLAIN));
    clickHouse.expect(request -> assertThat(URLDecoder.decode(request.getURI().getRawQuery(), StandardCharsets.UTF_8))
        .contains("state_type = 'interface'", "INTERVAL 2 HOUR", "GROUP BY source_id, state_key", "complete_full_snapshots"))
        .andRespond(withSuccess("""
            {"source_id":"a","latest_owner":"host-a","state_key":"front","last_seen_at":"2026-11-21 00:00:01.000","conflicted":0,"snapshot":"{\\"oper_status\\":\\"up\\",\\"addresses\\":[\\"192.0.2.9/27\\"],\\"mac_address\\":\\"02:00:00:00:00:09\\",\\"raw\\":\\"private text\\"}"}
            {"source_id":"a","latest_owner":"host-a","state_key":"back","last_seen_at":"2026-11-21 00:00:01.000","conflicted":0,"snapshot":"{\\"oper_status\\":\\"down\\",\\"addresses\\":[\\"10.0.0.4/16\\"]}"}
            {"source_id":"b","latest_owner":"host-b","state_key":"lan","last_seen_at":"2026-11-21 00:00:01.000","conflicted":1,"snapshot":"{\\"oper_status\\":\\"up\\",\\"addresses\\":[\\"10.3.0.4/16\\"]}"}
            """, MediaType.TEXT_PLAIN));
    var client = new ClickHouseClient(new ManagerProperties("test", "http://localhost",
        new ManagerProperties.ClickHouse("http://localhost:18123", "castrelyx", "default", "", "unused")), builder);
    var mvc = MockMvcBuilders.standaloneSetup(new AsuswrtInventoryController(client, jdbc)).build();
    mvc.perform(get("/api/topology/structure")).andExpect(status().isOk())
        .andExpect(jsonPath("$.routers[0].sourceId").value("collector-a"))
        .andExpect(jsonPath("$.routers[0].assetUid").isEmpty())
        .andExpect(jsonPath("$.routers[0].sections.ipv6.data.addresses[0].address").value("fd12::1/56"))
        .andExpect(jsonPath("$.routers[0].sections.ipv6.data.routes[0].gateway").value("fe80::10"))
        .andExpect(jsonPath("$.routers[0].sections.ipv6.data.routes[0].raw").doesNotExist())
        .andExpect(jsonPath("$.routers[0].sections.ipv6.data.neighbors[0].state").value("REACHABLE"))
        .andExpect(jsonPath("$.interfaces.length()").value(1))
        .andExpect(jsonPath("$.interfaces[0].addresses[0]").value("192.0.2.9/27"))
        .andExpect(jsonPath("$.interfaces[0].raw").doesNotExist())
        .andExpect(jsonPath("$.unavailable").isEmpty());
    clickHouse.verify();
  }

  @Test
  void topologyUsesBoundRoutersAndSummarizesConnectionsWithoutSendingRawLogs() throws Exception {
    JdbcDataSource dataSource = new JdbcDataSource();
    dataSource.setURL("jdbc:h2:mem:asus_topology_controller;DB_CLOSE_DELAY=-1");
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("CREATE TABLE assets (id BIGINT, asset_uid VARCHAR, asset_type VARCHAR, management_ip VARCHAR)");
    jdbc.execute("CREATE TABLE asset_source_bindings (asset_id BIGINT, source_type VARCHAR, source_id VARCHAR)");
    jdbc.update("""
        INSERT INTO assets VALUES (1, 'router-a', 'ROUTER', '192.0.2.1'),
          (2, 'router-b', 'ROUTER', '192.0.2.2'), (3, 'other-asset', 'LINUX_SERVER', '192.0.2.2')
        """);
    jdbc.update("INSERT INTO asset_source_bindings VALUES (1, 'SYSLOG', '192.0.2.1'), (2, 'SYSLOG', '192.0.2.2'), (3, 'SYSLOG', '192.0.2.2')");

    RestClient.Builder builder = RestClient.builder();
    MockRestServiceServer clickHouse = MockRestServiceServer.bindTo(builder).build();
    clickHouse.expect(request -> assertThat(URLDecoder.decode(request.getURI().getRawQuery(), StandardCharsets.UTF_8))
        .contains("source_id IN ('192.0.2.1')", "argMax(payload, observed_at)")
        .doesNotContain("192.0.2.2"))
        .andRespond(withSuccess("""
            {"source_id":"192.0.2.1","section":"wireless","latest_at":"2026-11-14 04:35:00.000","snapshot":"{\\"radios\\":[{\\"interface\\":\\"eth5\\",\\"ssid\\":\\"Lab\\",\\"raw\\":\\"device text\\"}],\\"stations\\":[]}"}
            {"source_id":"192.0.2.1","section":"connections","latest_at":"2026-11-14 04:35:01.000","snapshot":"{\\"connections\\":[{\\"nat\\":\\"SNAT\\",\\"destination\\":\\"203.0.113.5\\"},{\\"nat\\":\\"\\"},{\\"nat\\":\\"DNAT\\"}]}"}
            """, MediaType.TEXT_PLAIN));
    var client = new ClickHouseClient(new ManagerProperties("test", "http://localhost",
        new ManagerProperties.ClickHouse("http://localhost:18123", "castrelyx", "default", "", "unused")), builder);
    var mvc = MockMvcBuilders.standaloneSetup(new AsuswrtInventoryController(client, jdbc)).build();

    mvc.perform(get("/api/topology"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.routers.length()").value(1))
        .andExpect(jsonPath("$.routers[0].assetUid").value("router-a"))
        .andExpect(jsonPath("$.routers[0].sections.wireless.observedAt").value("2026-11-14T04:35:00Z"))
        .andExpect(jsonPath("$.routers[0].sections.wireless.data.radios[0].ssid").value("Lab"))
        .andExpect(jsonPath("$.routers[0].sections.wireless.data.radios[0].raw").doesNotExist())
        .andExpect(jsonPath("$.routers[0].sections.connections.data.natCount").value(2))
        .andExpect(jsonPath("$.routers[0].sections.connections.data.connections").doesNotExist())
        .andExpect(jsonPath("$.routers[0].sections.routes").doesNotExist());
    clickHouse.verify();
  }

  @Test
  void readsOnlyTheBoundRouterAndReturnsCollectedEmptySnapshots() throws Exception {
    JdbcDataSource dataSource = new JdbcDataSource();
    dataSource.setURL("jdbc:h2:mem:asus_inventory_controller;DB_CLOSE_DELAY=-1");
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("CREATE TABLE assets (id BIGINT, asset_uid VARCHAR, asset_type VARCHAR, management_ip VARCHAR)");
    jdbc.execute("CREATE TABLE asset_source_bindings (asset_id BIGINT, source_type VARCHAR, source_id VARCHAR)");
    jdbc.update("INSERT INTO assets VALUES (1, 'router-a', 'ROUTER', '192.0.2.1'), (2, 'router-b', 'ROUTER', '192.0.2.2')");
    jdbc.update("INSERT INTO asset_source_bindings VALUES (1, 'SYSLOG', '192.0.2.1')");

    RestClient.Builder builder = RestClient.builder();
    MockRestServiceServer clickHouse = MockRestServiceServer.bindTo(builder).build();
    clickHouse.expect(request -> assertThat(URLDecoder.decode(request.getURI().getRawQuery(), StandardCharsets.UTF_8))
        .contains("source_id = '192.0.2.1'", "section = 'forwarding'"))
        .andRespond(withSuccess("""
            {"observed_at":"2026-11-14 04:35:00.000","payload":"{\\"enabled\\":true,\\"configured\\":[],\\"active\\":[]}"}
            """, MediaType.TEXT_PLAIN));
    var client = new ClickHouseClient(new ManagerProperties("test", "http://localhost",
        new ManagerProperties.ClickHouse("http://localhost:18123", "castrelyx", "default", "", "unused")), builder);
    var mvc = MockMvcBuilders.standaloneSetup(new AsuswrtInventoryController(client, jdbc)).build();

    mvc.perform(get("/api/assets/by-uid/router-a/asuswrt/forwarding"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.observedAt").value("2026-11-14T04:35:00Z"))
        .andExpect(jsonPath("$.data.configured").isEmpty());
    mvc.perform(get("/api/assets/by-uid/router-b/asuswrt/forwarding")).andExpect(status().isNotFound());
    mvc.perform(get("/api/assets/by-uid/router-a/asuswrt/unknown")).andExpect(status().isBadRequest());
    clickHouse.verify();
  }
}
