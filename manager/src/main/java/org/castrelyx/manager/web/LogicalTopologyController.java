package org.castrelyx.manager.web;

import java.time.Instant;
import org.castrelyx.manager.telemetry.ClickHouseClient;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class LogicalTopologyController {
  private final ClickHouseClient clickHouse;

  public LogicalTopologyController(ClickHouseClient clickHouse) {
    this.clickHouse = clickHouse;
  }

  @GetMapping("/api/topology/logical")
  public ClickHouseClient.LogicalTopology topology(@RequestParam(defaultValue = "zeek") String source) {
    if (!"zeek".equals(source) && !"asus".equals(source) && !"combined".equals(source)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid logical topology source");
    }
    try {
      return clickHouse.queryLogicalTopology(source, Instant.now());
    } catch (RuntimeException e) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Logical topology storage unavailable", e);
    }
  }
}
