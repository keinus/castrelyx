package org.castrelyx.manager.web;

import org.castrelyx.manager.auth.AuthUser;
import org.castrelyx.manager.auth.CurrentUser;
import org.castrelyx.manager.hunt.v2.SecurityIncidentInbox;
import org.castrelyx.manager.hunt.v2.SecurityIncidentInbox.Status;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/security/incidents")
public class SecurityIncidentController {
  private final SecurityIncidentInbox inbox;

  public SecurityIncidentController(SecurityIncidentInbox inbox) {
    this.inbox = inbox;
  }

  @GetMapping
  public SecurityIncidentInbox.Page list(@RequestParam(required = false) Status status,
      @RequestParam(defaultValue = "50") int limit, @RequestParam(defaultValue = "0") int offset) {
    return inbox.list(status, limit, offset);
  }

  @GetMapping("/{id}")
  public SecurityIncidentInbox.Detail detail(@PathVariable String id,
      @RequestAttribute(CurrentUser.REQUEST_ATTRIBUTE) AuthUser user) {
    return inbox.detail(id).forUser(user);
  }

  @PostMapping("/{id}/acknowledge")
  public SecurityIncidentInbox.Detail acknowledge(@PathVariable String id,
      @RequestAttribute(CurrentUser.REQUEST_ATTRIBUTE) AuthUser user) {
    return inbox.transition(id, Status.ACKNOWLEDGED, user.username()).forUser(user);
  }

  @PostMapping("/{id}/resolve")
  public SecurityIncidentInbox.Detail resolve(@PathVariable String id,
      @RequestAttribute(CurrentUser.REQUEST_ATTRIBUTE) AuthUser user) {
    return inbox.transition(id, Status.RESOLVED, user.username()).forUser(user);
  }
}
