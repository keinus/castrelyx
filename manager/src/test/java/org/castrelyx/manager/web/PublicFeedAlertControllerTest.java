package org.castrelyx.manager.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PublicFeedAlertControllerTest {
  private JdbcTemplate db;
  private MockMvc mvc;

  @BeforeEach
  void createAlerts() {
    var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__Initial_manager_schema.sql")).execute(data);
    db = new JdbcTemplate(data);
    db.update("insert into alert_rules (id,name,rule_type,severity,expression_json) values (1,'Feed','feed','WARNING','{}')");
    db.update("insert into assets (id,asset_uid,name,asset_type) values (5,'local-router','Router','router')");
    mvc = MockMvcBuilders.standaloneSetup(new AlertController(db)).build();
  }

  @AfterEach
  void closeDatabase() {
    db.execute("shutdown");
  }

  @Test
  void onlyAnActualRecoveryMayResolveAFeedAndAcknowledgementIsIdempotent() throws Exception {
    insertAlert(42, null, "public-feed:fixture");
    mvc.perform(get("/api/alerts")).andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(42))
        .andExpect(jsonPath("$[0].stateKey").value("public-feed:fixture"))
        .andExpect(jsonPath("$[0].assetId").value(nullValue()));
    mvc.perform(post("/api/alerts/42/resolve")).andExpect(status().isConflict());
    mvc.perform(post("/api/alerts/42/acknowledge")).andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ACKNOWLEDGED"));
    var firstAcknowledgement = db.queryForObject("select acknowledged_at from alert_instances where id=42", Timestamp.class);
    mvc.perform(post("/api/alerts/42/acknowledge")).andExpect(status().isOk());
    assertThat(db.queryForObject("select acknowledged_at from alert_instances where id=42", Timestamp.class))
        .isEqualTo(firstAcknowledgement);
    mvc.perform(post("/api/alerts/42/resolve")).andExpect(status().isConflict());
    assertThat(db.queryForObject("select resolved_at from alert_instances where id=42", Timestamp.class)).isNull();
  }

  @Test
  void aStaleActionCannotReopenOrRetimestampAnAutomaticallyRecoveredFeed() throws Exception {
    insertAlert(42, null, "public-feed:fixture");
    var recovery = Timestamp.from(Instant.parse("2026-11-21T08:30:00Z"));
    db.update("update alert_instances set status='RESOLVED', resolved_at=? where id=42", recovery);
    mvc.perform(post("/api/alerts/42/acknowledge")).andExpect(status().isConflict());
    mvc.perform(post("/api/alerts/42/resolve")).andExpect(status().isConflict());
    mvc.perform(get("/api/alerts")).andExpect(status().isOk())
        .andExpect(jsonPath("$[0].status").value("RESOLVED"));
    assertThat(db.queryForObject("select resolved_at from alert_instances where id=42", Timestamp.class)).isEqualTo(recovery);
  }

  @Test
  void otherAlertsRetainNormalActionsAndTheRealAssetId() throws Exception {
    insertAlert(43, 5L, "router:fixture");
    mvc.perform(post("/api/alerts/43/acknowledge")).andExpect(status().isOk())
        .andExpect(jsonPath("$.assetId").value(5));
    mvc.perform(post("/api/alerts/43/resolve")).andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RESOLVED"));
  }

  private void insertAlert(long id, Long assetId, String key) {
    db.update("""
        insert into alert_instances (id,rule_id,asset_id,severity,status,title,state_key,first_seen_at,last_seen_at)
        values (?,1,?,'WARNING','ACTIVE','Test alert',?,current_timestamp,current_timestamp)
        """, id, assetId, key);
  }
}
