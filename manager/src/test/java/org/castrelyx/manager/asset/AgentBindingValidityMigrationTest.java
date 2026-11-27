package org.castrelyx.manager.asset;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class AgentBindingValidityMigrationTest {
  @Test
  void migratedBindingStartsAtMigrationTime() {
    var dataSource = new DriverManagerDataSource(
        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    var db = new JdbcTemplate(dataSource);
    try {
      new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__Initial_manager_schema.sql"))
          .execute(dataSource);
      db.update("insert into assets (id,asset_uid,name,asset_type) values (1,'host','Host','LINUX_SERVER')");
      var old = Timestamp.from(Instant.parse("2021-01-01T00:00:00Z"));
      db.update("""
          insert into asset_source_bindings (asset_id,source_type,source_id,created_at,last_seen_at)
          values (1,'AGENT','agent',?,?)
          """, old, old);

      Instant beforeMigration = Instant.now().minusMillis(1);
      new ResourceDatabasePopulator(new ClassPathResource("db/migration/V13__Agent_binding_validity.sql"))
          .execute(dataSource);

      var started = db.queryForObject("select attributed_since from asset_source_bindings", Timestamp.class);
      assertThat(started.toInstant()).isBetween(beforeMigration, Instant.now().plusMillis(1));
    } finally {
      db.execute("shutdown");
    }
  }
}
