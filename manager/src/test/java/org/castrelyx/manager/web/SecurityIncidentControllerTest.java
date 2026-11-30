package org.castrelyx.manager.web;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.Cookie;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.castrelyx.manager.auth.LocalAuthProvider;
import org.castrelyx.manager.auth.Role;
import org.castrelyx.manager.hunt.v2.PriorityHunt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:incident-inbox;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "manager.incidents.webhook-url=",
    "manager.hunt.priority-enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SecurityIncidentControllerTest {
  private static final String BASE = "/api/security/incidents";
  @Autowired MockMvc mvc;
  @Autowired LocalAuthProvider auth;
  @Autowired JdbcTemplate db;
  @Autowired ObjectMapper json;

  @BeforeEach
  void clearInbox() {
    db.update("delete from security_incident_notifications");
    db.update("delete from security_incidents where merged_into is not null");
    db.update("delete from security_incidents");
  }

  private Cookie login(Role role) {
    var user = auth.createLocalUser("inbox-" + UUID.randomUUID(), "fixture-password", "tester", role);
    return new Cookie(AuthController.SESSION_COOKIE, auth.createSession(user));
  }

  @Test
  void authenticatedViewerCanReadTheSharedInbox() throws Exception {
    mvc.perform(get(BASE)).andExpect(status().isUnauthorized());
    mvc.perform(get("/manager" + BASE).contextPath("/manager")).andExpect(status().isUnauthorized());
    mvc.perform(get(BASE).cookie(login(Role.VIEWER)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isArray())
        .andExpect(jsonPath("$.openCount").isNumber())
        .andExpect(jsonPath("$.notificationConfigured").value(false))
        .andExpect(jsonPath("$.notificationChannel").value("NONE"))
        .andExpect(jsonPath("$.latestInboxNotification").hasJsonPath())
        .andExpect(jsonPath("$.latestInboxNotification").value(nullValue()));
  }

  private String incident(String status, int minute, String mergedInto) throws Exception {
    String id = UUID.randomUUID().toString();
    Instant at = Instant.parse("2026-01-05T02:00:00Z").plusSeconds(60L * minute);
    var evidence = new PriorityHunt.Evidence("wire", "router", "zeek.conn", at, "Periodic connection");
    var match = new PriorityHunt.Match("group", "Repeated connection", "asset-1", "Workstation",
        "10.0.0.9", "192.0.2.42", "router", "P1", "HIGH", at, at, 21,
        List.of("Indicator matched"), List.of(), List.of(evidence));
    ObjectNode snapshot = json.valueToTree(match);
    snapshot.put("raw", "private-telemetry");
    var when = Timestamp.from(at);
    db.update("""
        insert into security_incidents
          (id,case_id,merged_into,title,asset_uid,asset_name,destination_ip,flow_count,
           first_seen_at,last_seen_at,opened_at,status,match_json)
        values (?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, id, UUID.randomUUID().toString(), mergedInto, match.title(), match.assetUid(), match.assetName(),
        match.destinationIp(), 21, when, when, when, status, snapshot.toString());
    db.update("""
        insert into security_incident_notifications(incident_id,status,attempts,next_attempt_at,last_error)
        values (?,'RETRY',2,?,'private-delivery-diagnostic')
        """, id, when);
    return id;
  }

  @Test
  void paginationAndStatusCountsExcludeMergedRowsAndPreserveGlobalOpenCount() throws Exception {
    String latest = incident("OPEN", 5, null);
    String earlier = incident("OPEN", 1, null);
    incident("OPEN", 10, latest);
    String resolved = incident("RESOLVED", 3, null);
    Cookie viewer = login(Role.VIEWER);
    mvc.perform(get(BASE).cookie(viewer).param("status", "OPEN").param("limit", "1").param("offset", "1"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].id").value(earlier))
        .andExpect(jsonPath("$.items[0].match").doesNotExist()).andExpect(jsonPath("$.total").value(2));
    mvc.perform(get(BASE).cookie(viewer).param("status", "RESOLVED"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(resolved))
        .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.openCount").value(2));
    mvc.perform(get(BASE).cookie(viewer).param("limit", "101")).andExpect(status().isBadRequest());
    mvc.perform(get(BASE).cookie(viewer).param("offset", "-1")).andExpect(status().isBadRequest());
    mvc.perform(get(BASE).cookie(viewer).param("status", "UNKNOWN")).andExpect(status().isBadRequest());
  }

  @Test
  void unfilteredInboxShowsOutstandingWorkAheadOfNewerClosedIncidents() throws Exception {
    String oldestOpen = incident("OPEN", 1, null);
    String latestOpen = incident("OPEN", 2, null);
    String acknowledged = incident("ACKNOWLEDGED", 5, null);
    String resolved = incident("RESOLVED", 10, null);
    mvc.perform(get(BASE).cookie(login(Role.VIEWER))).andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].id").value(latestOpen))
        .andExpect(jsonPath("$.items[1].id").value(oldestOpen))
        .andExpect(jsonPath("$.items[2].id").value(acknowledged))
        .andExpect(jsonPath("$.items[3].id").value(resolved));
  }

  @Test
  void latestNativeReceiptUsesDeliveryTimeAndIgnoresPaginationAndStatusFilter() throws Exception {
    String first = incident("OPEN",8,null), latest = incident("OPEN",1,null);
    String webhook = incident("OPEN",9,null), alias = incident("OPEN",12,first);
    String resolved = incident("RESOLVED",10,null), acknowledged = incident("ACKNOWLEDGED",11,null);
    Instant sent = Instant.parse("2026-01-05T10:00:00Z");
    receipt(first,"INBOX",sent.minusSeconds(10));
    receipt(latest,"INBOX",sent);
    receipt(webhook,"SENT",sent.plusSeconds(60));
    receipt(alias,"INBOX",sent.plusSeconds(62));
    receipt(resolved,"INBOX",sent.plusSeconds(63));
    receipt(acknowledged,"INBOX",sent.plusSeconds(64));
    Cookie viewer = login(Role.VIEWER);
    mvc.perform(get(BASE).cookie(viewer).param("status","RESOLVED").param("limit","1").param("offset","20"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0))
        .andExpect(jsonPath("$.notificationChannel").value("NONE"))
        .andExpect(jsonPath("$.latestInboxNotification.incidentId").value(latest))
        .andExpect(jsonPath("$.latestInboxNotification.title").value("Repeated connection"))
        .andExpect(jsonPath("$.latestInboxNotification.receivedAt").value(sent.toString()));
    mvc.perform(get(BASE + "/" + webhook).cookie(viewer)).andExpect(status().isOk())
        .andExpect(jsonPath("$.notificationStatus").value("SENT"));
    mvc.perform(get(BASE + "/" + latest).cookie(viewer)).andExpect(status().isOk())
        .andExpect(jsonPath("$.notificationStatus").value("INBOX"))
        .andExpect(jsonPath("$.notifiedAt").value(sent.toString()));
    db.update("update security_incidents set status='ACKNOWLEDGED' where id=?",latest);
    mvc.perform(get(BASE).cookie(viewer)).andExpect(status().isOk())
        .andExpect(jsonPath("$.latestInboxNotification.incidentId").value(first));
  }

  private void receipt(String id, String channelStatus, Instant receivedAt) {
    db.update("update security_incident_notifications set status=?,sent_at=? where incident_id=?",
        channelStatus,Timestamp.from(receivedAt),id);
  }

  @Test
  void sameMillisecondReceiptsReturnTheLargerIncidentIdForTheNotificationWatermark() throws Exception {
    var ids = List.of(incident("OPEN",1,null),incident("OPEN",2,null)).stream().sorted().toList();
    Instant sameTime = Instant.parse("2026-01-05T10:00:00.123Z");
    for (String id : ids) receipt(id,"INBOX",sameTime);
    mvc.perform(get(BASE).cookie(login(Role.VIEWER))).andExpect(status().isOk())
        .andExpect(jsonPath("$.latestInboxNotification.receivedAt").value(sameTime.toString()))
        .andExpect(jsonPath("$.latestInboxNotification.incidentId").value(ids.getLast()));
  }

  @Test
  void sharedDetailResolvesOldLinksAndExposesOnlyTheApprovedEvidenceAndDeliveryFields() throws Exception {
    String id = incident("OPEN", 1, null), alias = incident("OPEN", 0, id);
    Cookie viewer = login(Role.VIEWER);
    mvc.perform(get(BASE + "/" + alias).cookie(viewer))
        .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id))
        .andExpect(jsonPath("$.priority").value("P1")).andExpect(jsonPath("$.flowCount").value(21))
        .andExpect(jsonPath("$.notificationStatus").value("RETRY"))
        .andExpect(jsonPath("$.notificationAttempts").value(2))
        .andExpect(jsonPath("$.match.evidence[0].summary").value("Periodic connection"))
        .andExpect(content().string(not(containsString("private-telemetry"))))
        .andExpect(content().string(not(containsString("private-delivery-diagnostic"))));
    mvc.perform(get(BASE + "/missing").cookie(viewer)).andExpect(status().isNotFound());
  }

  @Test void legacyRawEvidenceInIncidentDetailsFollowsTheReadersRole() throws Exception {
    String id = incident("OPEN", 1, null);
    var snapshot = (ObjectNode) json.readTree(db.queryForObject(
        "select match_json from security_incidents where id=?", String.class, id));
    var evidence = (ObjectNode) snapshot.path("evidence").get(0);
    evidence.put("kind", "command_line").put("summary", "legacy command token=fixture-value");
    db.update("update security_incidents set match_json=? where id=?", snapshot.toString(), id);
    mvc.perform(get(BASE + "/" + id).cookie(login(Role.VIEWER))).andExpect(status().isOk())
        .andExpect(content().string(not(containsString("legacy command"))))
        .andExpect(jsonPath("$.match.evidence[0].id").value("wire"));
    act(id + "/acknowledge", login(Role.OPERATOR)).andExpect(status().isOk())
        .andExpect(content().string(containsString("legacy command")))
        .andExpect(content().string(not(containsString("fixture-value"))));
    mvc.perform(get(BASE + "/" + id).cookie(login(Role.ADMIN))).andExpect(status().isOk())
        .andExpect(content().string(containsString("token=fixture-value")));
  }

  private ResultActions act(String path, Cookie actor) throws Exception {
    var session = mvc.perform(get("/api/security/hunt/v2/session").cookie(actor)).andReturn().getResponse();
    String token = json.readTree(session.getContentAsByteArray()).path("csrfToken").asText();
    return mvc.perform(post(BASE + "/" + path).cookie(actor).header("X-Hunt-CSRF", token));
  }

  @Test
  void operatorsShareMonotonicActionsWithAdministratorsAndRepeatedRequestsRetainTheFirstActor() throws Exception {
    String id = incident("OPEN", 4, null), alias = incident("OPEN", 2, id);
    Cookie operator = login(Role.OPERATOR), admin = login(Role.ADMIN);
    String acknowledgedBy = auth.currentUser(operator.getValue()).username();
    String resolvedBy = auth.currentUser(admin.getValue()).username();
    mvc.perform(post(BASE + "/" + id + "/acknowledge")).andExpect(status().isUnauthorized());
    mvc.perform(post(BASE + "/" + id + "/acknowledge").cookie(operator)).andExpect(status().isForbidden());
    act(id + "/resolve", login(Role.VIEWER)).andExpect(status().isForbidden());
    act(alias + "/acknowledge", operator).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id))
        .andExpect(jsonPath("$.status").value("ACKNOWLEDGED")).andExpect(jsonPath("$.acknowledgedBy").value(acknowledgedBy));
    act(id + "/acknowledge", admin).andExpect(status().isOk()).andExpect(jsonPath("$.acknowledgedBy").value(acknowledgedBy));
    act(id + "/resolve", admin).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RESOLVED"))
        .andExpect(jsonPath("$.resolvedBy").value(resolvedBy)).andExpect(jsonPath("$.match.evidence").isArray());
    act(alias + "/resolve", operator).andExpect(status().isOk()).andExpect(jsonPath("$.resolvedBy").value(resolvedBy));
    act(id + "/acknowledge", operator).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RESOLVED"));
    mvc.perform(get(BASE + "/" + alias).cookie(login(Role.VIEWER))).andExpect(status().isOk())
        .andExpect(jsonPath("$.resolvedBy").value(resolvedBy)).andExpect(jsonPath("$.acknowledgedBy").value(acknowledgedBy));
    String opened = incident("OPEN", 1, null);
    act(opened + "/resolve", operator).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RESOLVED"));
  }
}
