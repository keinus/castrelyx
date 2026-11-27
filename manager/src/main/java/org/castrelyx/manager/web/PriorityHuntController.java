package org.castrelyx.manager.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.castrelyx.manager.auth.AuthUser;
import org.castrelyx.manager.auth.CurrentUser;
import org.castrelyx.manager.hunt.v2.PriorityHunt;
import org.castrelyx.manager.hunt.v2.PriorityHuntStore;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/security/hunt/v2/priority-cases")
public class PriorityHuntController {
  private final PriorityHuntStore store;

  public PriorityHuntController(PriorityHuntStore store) {
    this.store = store;
  }

  @GetMapping
  public PriorityHunt.Queue list(@RequestParam(required = false) String assetUid) {
    return store.list(assetUid);
  }

  @PostMapping("/{id}/investigation")
  public Map<String, String> investigate(@PathVariable String id, HttpServletRequest request) {
    var user = (AuthUser) request.getAttribute(CurrentUser.REQUEST_ATTRIBUTE);
    return Map.of("id", store.investigate(id, user));
  }
}
