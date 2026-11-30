package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.castrelyx.manager.hunt.v2.PriorityHunt.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class PriorityHuntSourceLedgerTest {
  private static final Instant START = Instant.parse("2026-11-20T09:00:00Z");
  private static final String SCOPE = "account";
  private EmbeddedDatabase memory;
  private JdbcTemplate mariaAdmin;
  private String schema;
  private JdbcTemplate db;
  private PriorityHuntSourceLedger ledger;
  private TransactionTemplate tx;

  @BeforeEach void start() {
    String maria=System.getenv("HUNT_TEST_MARIADB_BASE_URL");
    DataSource database;
    if (maria==null || maria.isBlank()) {
      memory=new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2)
          .setName("ledger-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE").build();
      database=memory;
    } else {
      String user=System.getenv("HUNT_TEST_MARIADB_USER"), password=System.getenv("HUNT_TEST_MARIADB_PASSWORD");
      mariaAdmin=new JdbcTemplate(new DriverManagerDataSource(maria,user,password));
      schema="incident_qa_"+UUID.randomUUID().toString().replace("-","");
      mariaAdmin.execute("create database "+schema);
      database=new DriverManagerDataSource(maria+"/"+schema,user,password);
    }
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V26__Hunt_source_intervals.sql")).execute(database);
    db = new JdbcTemplate(database);
    ledger = new PriorityHuntSourceLedger(db);
    tx = new TransactionTemplate(new DataSourceTransactionManager(database));
  }

  @AfterEach void close() {
    if (memory!=null) memory.shutdown();
    if (schema!=null) mariaAdmin.execute("drop database if exists "+schema);
  }

  @Test void preservesDisjointHistoricalAndLiveIntervalsAndClearsOnlyProvenOverlap() {
    record(45, measure(30,40,ready("A"),clip("B")), measure(0,10,ready("A"),clip("B")));
    record(46, measure(5,15,ready("A")), measure(8,12,ready("B")));
    record(47, measure(0,10,clip("B"))); // a repeated broad clipping does not annul confirmed B evidence
    assertThat(spans("A")).containsExactly("READY 0..15","READY 30..40");
    assertThat(spans("B")).containsExactly("CLIPPED 0..8","READY 8..12","CLIPPED 30..40");
    assertThat(spans("unknown")).isEmpty();
  }

  @Test void unsupportedAndFailedInputAreRememberedWithoutAutomaticRetries() {
    record(20, measure(0,4,source("A","PARTIAL","프로세스 자료 부족"),source("B","FAILED","조회 오류")),
        measure(9,12,source("A","PARTIAL","프로세스 자료 부족"),source("B","FAILED","조회 오류")));
    assertThat(spans("A")).containsExactly("PARTIAL 0..4","PARTIAL 9..12");
    assertThat(spans("B")).containsExactly("FAILED 0..4","FAILED 9..12");
    assertThat(ledger.retry(SCOPE,time(23))).isNull();
  }

  @Test void newerSourceAvailabilityUpdatesItsExactSliceAndTargetedUnsupportedResultRetiresOnlyThatClip() {
    record(20,measure(0,12,source("A","FAILED","조회 오류"),clip("B")));
    record(21,measure(3,6,source("A","WAITING","첫 자료 대기")));
    assertThat(spans("A")).containsExactly("FAILED 0..3","WAITING 3..6","FAILED 6..12");
    var retry=ledger.retry(SCOPE,time(22));
    tx.executeWithoutResult(t -> ledger.retried(SCOPE,retry,time(22),
        measure(0,12,source("B","PARTIAL","프로세스 자료 부족"))));
    assertThat(spans("B")).containsExactly("PARTIAL 0..5","CLIPPED 5..12");
  }

  @Test void rotatesDueSourcesAndSlicesAfterRestartAndBacksOffFailedReads() {
    record(60, measure(0,16,clip("A"),clip("B")));
    var first=ledger.retry(SCOPE,time(61));
    assertThat(first).isNotNull();
    assertThat(first.from()).isEqualTo(START);
    assertThat(Duration.between(first.from(),first.until())).isPositive().isLessThanOrEqualTo(Duration.ofMinutes(5));
    tx.executeWithoutResult(t -> ledger.retried(SCOPE,first,time(61),null));
    ledger=new PriorityHuntSourceLedger(db);
    var second=ledger.retry(SCOPE,time(61));
    assertThat(second.source()).isNotEqualTo(first.source());
    tx.executeWithoutResult(t -> ledger.retried(SCOPE,second,time(61),null));
    assertThat(ledger.retry(SCOPE,time(61))).isNull();
    var next=ledger.retry(SCOPE,time(65));
    assertThat(next.from()).isEqualTo(first.until());
    assertThat(ledger.retry("different scope",time(65))).isNull();
  }

  @Test void retryUsesOnlyMeasuredIntersectionForTheRequestedSource() {
    record(60, measure(0,12,clip("A"),source("B","WAITING","첫 수신 대기")));
    var retry=ledger.retry(SCOPE,time(61));
    var partial=measure(1,2,ready("A"),ready("B"));
    tx.executeWithoutResult(t -> ledger.retried(SCOPE,retry,time(61),partial));
    assertThat(spans("A")).containsExactly("CLIPPED 0..1","READY 1..2","CLIPPED 2..12");
    assertThat(spans("B")).containsExactly("WAITING 0..12");
    var unmeasured=ledger.retry(SCOPE,time(65));
    tx.executeWithoutResult(t -> ledger.retried(SCOPE,unmeasured,time(65),measure(0,12,ready("B"))));
    assertThat(spans("A")).containsExactly("CLIPPED 0..1","READY 1..2","CLIPPED 2..12");
    assertThat(ledger.retry(SCOPE,time(65))).isNull();
  }

  @Test void newlyDiscoveredClipsCannotStarveAnOlderDueSource() {
    record(20,measure(0,10,clip("old")));
    var first=ledger.retry(SCOPE,time(21));
    tx.executeWithoutResult(t -> ledger.retried(SCOPE,first,time(21),null));
    record(25,measure(20,25,clip("new")));
    assertThat(ledger.retry(SCOPE,time(25)).source()).isEqualTo("old");
  }

  @Test void repeatedWindowsCoalesceAndExpiredDataCannotReopen() {
    for (int i=1;i<=24;i++) record(50+i,measure(i-1,i+8,ready("A"),clip("B")));
    assertThat(spans("A")).containsExactly("READY 0..32");
    assertThat(spans("B")).containsExactly("CLIPPED 0..32");
    Instant after=START.plus(Duration.ofDays(30)).plusSeconds(60*20);
    tx.executeWithoutResult(t -> ledger.record(SCOPE,after,List.of(measure(0,10,clip("C")))));
    assertThat(spans("A")).containsExactly("READY 20..32");
    assertThat(spans("B")).containsExactly("CLIPPED 20..32");
    assertThat(spans("C")).isEmpty();
    assertThat(ledger.retry(SCOPE,after.plus(Duration.ofDays(1)))).isNull();
  }

  @Test void publicationRollsBackWithItsOwnerTransaction() {
    tx.executeWithoutResult(t -> {
      ledger.record(SCOPE,time(20),List.of(measure(0,10,clip("A"))));
      t.setRollbackOnly();
    });
    assertThat(new PriorityHuntSourceLedger(db).retry(SCOPE,time(25))).isNull();
  }

  private void record(int minute, Coverage... measurements) {
    tx.executeWithoutResult(t -> ledger.record(SCOPE,time(minute),List.of(measurements)));
  }
  private List<String> spans(String source) {
    return db.query("""
        select i.coverage_state,i.range_from,i.range_until from hunt_priority_source_intervals i
        join hunt_priority_source_ledger s on s.scope_id=i.scope_id and s.source_key=i.source_key
        where s.scope_id=? and s.source_id=? order by i.range_from
        """,(r,n) -> r.getString(1)+" "+Duration.between(START,r.getTimestamp(2).toInstant()).toMinutes()
                     +".."+Duration.between(START,r.getTimestamp(3).toInstant()).toMinutes(),SCOPE,source);
  }
  private static Instant time(int minute) { return START.plusSeconds(60L*minute); }
  private static SourceCoverage ready(String id) { return source(id,"READY","확인"); }
  private static SourceCoverage clip(String id) { return source(id,"PARTIAL","조회가 제한되어 판정을 보류했습니다."); }
  private static SourceCoverage source(String id,String status,String message) {
    return new SourceCoverage(id,null,status,null,message);
  }
  private static Coverage measure(int from,int until,SourceCoverage... sources) {
    return new Coverage("ACCOUNT_SEQUENCE","PARTIAL","입력별 검사",null,time(from),time(until),null,null,List.of(sources));
  }
}
