package org.castrelyx.manager.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.castrelyx.manager.auth.AuthUser;
import org.castrelyx.manager.auth.CurrentUser;
import org.castrelyx.manager.hunt.v2.HuntOverview;
import org.castrelyx.manager.hunt.v2.HuntRedaction;
import org.castrelyx.manager.hunt.v2.PriorityHunt;
import org.castrelyx.manager.hunt.v2.PriorityHuntStore;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/security/hunt/v2/priority-cases")
public class PriorityHuntController {
  private final PriorityHuntStore store;
  private final HuntOverview overview;

  public PriorityHuntController(PriorityHuntStore store, HuntOverview overview) {
    this.store = store;
    this.overview = overview;
  }

  @GetMapping
  public PriorityHunt.Queue list(@RequestParam(required = false) String assetUid,
      @RequestAttribute(CurrentUser.REQUEST_ATTRIBUTE) AuthUser user) {
    var queue = store.list(assetUid);
    var cases = queue.cases().stream().map(item -> new PriorityHunt.Item(item.id(),
        HuntRedaction.priorityMatch(item.match(), user), item.relatedCaseIds(), item.changeReason(), item.changedAt())).toList();
    return new PriorityHunt.Queue(queue.status(), queue.message(), queue.lastAttemptAt(), queue.lastSuccessAt(), cases, queue.coverage());
  }

  @GetMapping("/overview")
  public HuntOverview.View overview(@RequestAttribute(CurrentUser.REQUEST_ATTRIBUTE) AuthUser user) {
    return overview.read(user);
  }

  @PostMapping("/{id}/investigation")
  public Map<String, String> investigate(@PathVariable String id, HttpServletRequest request) {
    var user = (AuthUser) request.getAttribute(CurrentUser.REQUEST_ATTRIBUTE);
    return Map.of("id", store.investigate(id, user));
  }
}
