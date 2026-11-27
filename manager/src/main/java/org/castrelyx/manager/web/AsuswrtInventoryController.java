package org.castrelyx.manager.web;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.castrelyx.manager.telemetry.ClickHouseClient;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
public class AsuswrtInventoryController {
  private static final Set<String> SECTIONS = Set.of(
      "wireless", "dhcp", "ipv6", "routes", "forwarding", "connections", "security");
  private static final String REGISTERED_ROUTERS = """
      SELECT DISTINCT asset.asset_uid, binding.source_id
      FROM assets asset JOIN asset_source_bindings binding ON binding.asset_id = asset.id
      WHERE asset.asset_type = 'ROUTER' AND binding.source_type = 'SYSLOG'
        AND binding.source_id = asset.management_ip
        AND NOT EXISTS (
          SELECT 1 FROM asset_source_bindings other
          WHERE other.source_type = 'SYSLOG' AND other.source_id = binding.source_id AND other.asset_id <> asset.id
        )
      """;

  private final ClickHouseClient clickHouse;
  private final JdbcTemplate jdbc;

  public AsuswrtInventoryController(ClickHouseClient clickHouse, JdbcTemplate jdbc) {
    this.clickHouse = clickHouse;
    this.jdbc = jdbc;
  }

  @GetMapping("/assets/by-uid/{assetUid}/asuswrt/{section}")
  public Map<String, Object> inventory(@PathVariable String assetUid, @PathVariable String section,
      @RequestParam(defaultValue = "0") int offset) {
    if (!SECTIONS.contains(section) || offset < 0 || offset > 100_000 || (!"security".equals(section) && offset != 0)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid ASUSWRT inventory request");
    }
    var sources = jdbc.query(REGISTERED_ROUTERS + " AND asset.asset_uid = ?",
        (row, index) -> row.getString("source_id"), assetUid);
    if (sources.size() != 1) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Router source is not registered");
    }
    try {
      return clickHouse.queryAsuswrtInventory(sources.getFirst(), section, offset);
    } catch (RuntimeException e) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ASUSWRT inventory storage unavailable", e);
    }
  }

  @GetMapping("/topology")
  public Map<String, List<RouterTopology>> topology() {
    var sources = jdbc.query(REGISTERED_ROUTERS + " ORDER BY asset.asset_uid",
        (row, index) -> new RouterSource(row.getString("asset_uid"), row.getString("source_id")));
    try {
      var inventory = clickHouse.queryAsuswrtTopology(sources.stream().map(RouterSource::sourceId).toList());
      var routers = sources.stream()
          .map(source -> new RouterTopology(source.assetUid(), inventory.getOrDefault(source.sourceId(), Map.of())))
          .toList();
      return Map.of("routers", routers);
    } catch (RuntimeException e) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Network topology inventory unavailable", e);
    }
  }

  private record RouterSource(String assetUid, String sourceId) {}

  public record RouterTopology(String assetUid, Map<String, ClickHouseClient.TopologySnapshot> sections) {}

  public record ObservedRouter(String sourceId, String assetUid, Map<String, ClickHouseClient.TopologySnapshot> sections) {}
  public record LogicalInventory(List<ObservedRouter> routers, List<ClickHouseClient.TopologyInterface> interfaces, List<String> unavailable) {}

  @GetMapping("/topology/structure")
  public LogicalInventory structure() {
    var unavailable = new ArrayList<String>();
    var routers = new ArrayList<ObservedRouter>();
    var names = new HashMap<String, String>();
    List<ClickHouseClient.TopologyInterface> interfaces = List.of();
    try {
      jdbc.query(REGISTERED_ROUTERS, (row, index) -> new RouterSource(row.getString("asset_uid"), row.getString("source_id")))
          .forEach(source -> names.put(source.sourceId(), source.assetUid()));
    } catch (org.springframework.dao.DataAccessException e) {
      unavailable.add("등록 자산 이름");
    }
    try {
      clickHouse.queryRecentRouterStructure().forEach((source, sections) ->
          routers.add(new ObservedRouter(source, names.get(source), sections)));
    } catch (RuntimeException e) {
      unavailable.add("라우터 수집값");
    }
    try {
      interfaces = clickHouse.queryTopologyInterfaces();
    } catch (RuntimeException e) {
      unavailable.add("에이전트 인터페이스");
    }
    if (unavailable.contains("라우터 수집값") && unavailable.contains("에이전트 인터페이스"))
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Logical network inventory unavailable");
    return new LogicalInventory(routers, interfaces, unavailable);
  }
}
