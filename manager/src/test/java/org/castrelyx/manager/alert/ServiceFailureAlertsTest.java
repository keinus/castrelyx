package org.castrelyx.manager.alert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import org.castrelyx.manager.telemetry.ClickHouseClient;
import org.castrelyx.manager.telemetry.ClickHouseClient.ServiceState;
import org.castrelyx.manager.web.AlertController;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;

class ServiceFailureAlertsTest {
  @Test
  void recordsOneOperationalWarningUntilRecoveryIsObserved() {
    var dataSource = new DriverManagerDataSource("jdbc:h2:mem:service_failure;MODE=MariaDB;DB_CLOSE_DELAY=-1", "sa", "");
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__Initial_manager_schema.sql")).execute(dataSource);
    var db = new JdbcTemplate(dataSource);
    db.update("insert into assets(asset_uid, name, asset_type, status) values ('nas', 'NAS', 'LINUX_SERVER', 'active')");
    new DefaultAlertRuleSeeder(db).seed();
    var controller = new AlertController(db);
    var clickHouse = mock(ClickHouseClient.class);
    var alerts = new ServiceFailureAlerts(db, clickHouse, new DataSourceTransactionManager(dataSource));
    var failedAt = Instant.parse("2026-11-27T07:38:23Z");

    when(clickHouse.queryServiceStates(null, false)).thenReturn(List.of(
        service("nginx.service", "failed", failedAt), service("backup.service", "exited", failedAt)));
    alerts.refresh();
    assertThat(controller.alerts()).singleElement().satisfies(alert -> {
      assertThat(alert.title()).contains("NAS", "nginx.service");
      assertThat(alert.severity()).isEqualTo(Severity.WARNING);
      assertThat(alert.status()).isEqualTo(AlertStatus.ACTIVE);
    });
    long first = controller.alerts().getFirst().id();
    assertThatThrownBy(() -> controller.resolve(first)).isInstanceOf(ResponseStatusException.class);
    controller.acknowledge(first);

    when(clickHouse.queryServiceStates(null, false)).thenReturn(List.of(service("nginx.service", "failed", failedAt.plusSeconds(60))));
    alerts.refresh();
    when(clickHouse.queryServiceStates(null, false)).thenReturn(List.of());
    alerts.refresh();
    assertThat(controller.alerts()).singleElement().satisfies(alert -> {
      assertThat(alert.id()).isEqualTo(first);
      assertThat(alert.status()).isEqualTo(AlertStatus.ACKNOWLEDGED);
    });

    when(clickHouse.queryServiceStates(null, false)).thenReturn(List.of(service("nginx.service", "running", failedAt.plusSeconds(120))));
    alerts.refresh();
    when(clickHouse.queryServiceStates(null, false)).thenReturn(List.of(service("nginx.service", "failed", failedAt.plusSeconds(60))));
    alerts.refresh();
    assertThat(controller.alerts()).singleElement().satisfies(alert -> assertThat(alert.status()).isEqualTo(AlertStatus.RESOLVED));

    when(clickHouse.queryServiceStates(null, false)).thenReturn(List.of(service("nginx.service", "failed", failedAt.plusSeconds(180))));
    alerts.refresh();
    assertThat(controller.alerts()).extracting(AlertInstance::status).containsExactly(AlertStatus.ACTIVE, AlertStatus.RESOLVED);
  }

  private static ServiceState service(String name, String status, Instant at) {
    return new ServiceState("nas", name, name, null, status, false, at);
  }
}
