package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.castrelyx.manager.asset.Asset;
import org.castrelyx.manager.asset.AssetType;
import org.castrelyx.manager.config.ManagerProperties;
import org.castrelyx.manager.telemetry.CanonicalTelemetrySchema;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "HUNT_TEST_CLICKHOUSE_URL", matches = ".+")
class PriorityHuntFirewallIntegrationTest {
  private static final String SRC = "203.0.113.12", DST = "10.1.0.22", EDGE = "edge", AGENT = "endpoint";
  private final Instant start = Instant.now().truncatedTo(ChronoUnit.DAYS).minusSeconds(310);
  private final String endpoint = System.getenv("HUNT_TEST_CLICKHOUSE_URL");
  private final String database = "hunt_firewall_test_" + UUID.randomUUID().toString().replace("-","");
  private final ObjectMapper json = new ObjectMapper();
  private final HttpClient http = HttpClient.newHttpClient();
  private final HuntStorage storage = new HuntStorage(new ManagerProperties("test","http://localhost",
      new ManagerProperties.ClickHouse(endpoint,database,"huntqa","huntqa-local-only","unused")),json);
  private final PriorityHuntFirewall reader = new PriorityHuntFirewall(storage);
  private final List<Map<String,Object>> pending = new ArrayList<>();
  private final Asset target = new Asset(1,"asset", "Target", AssetType.WINDOWS_SERVER,DST,"","","",start,start);
  private final List<PriorityHunt.Binding> bindings = List.of(new PriorityHunt.Binding(AGENT,"asset",start.minusSeconds(300)));

  @BeforeEach void setup() throws Exception {
    execute("CREATE DATABASE " + database);
    execute(CanonicalTelemetrySchema.createEvents(database));
  }

  @AfterEach void cleanup() throws Exception { execute("DROP DATABASE IF EXISTS " + database); }

  @Test void nativeDropTrustDirectionServiceAndLateCorrectionsMatchInBothStorageSchemas() throws Exception {
    for (int i=0;i<10;i++) block("asus",i,40+i);
    block("asus",11,82).put("program","other");
    block("asus",12,83).put("provider","other");
    block("asus",13,84).put("message", "ACCEPT SRC="+SRC+" DST="+DST+" PROTO=TCP SPT=50000 DPT=84");
    block("asus",14,85).put("message", "DROP IN=wan SRC="+SRC+" DST="+DST+" PROTO=UDP SPT=50000 DPT=85");
    block("asus",15,86).put("message", "DROP IN=wan SRC="+SRC+" DST="+DST+" PROTO=TCP SPT=50000 DPT=86000");
    for (int i=0;i<9;i++) block("second",i+1,100+i);
    block("early", 2,100).put("stored_at",start.plusSeconds(3605).toString());
    for (int i=0;i<10;i++) {
      wire("SECURITY_ROUTER",i==9 ? "other" : EDGE,35+i,"uid-"+i,"REJ",SRC,DST,40+i);
      wire("SYSLOG","forged",25+i,"synthetic-"+i,"S0",SRC,DST,40+i);
      wire("SECURITY_ROUTER","wrong-direction",35+i,"out-"+i,"REJ",DST,SRC,40+i);
    }
    wire("SECURITY_ROUTER",EDGE,45,"wrong-port","SF",SRC,DST,22);
    wire("SECURITY_ROUTER",EDGE,46,"established","SF",SRC,DST,44);
    wire("SECURITY_ROUTER",EDGE,47,"last","REJ",SRC,DST,49).put("stored_at",start.plusSeconds(3600).toString());
    flush();
    for (boolean physical : List.of(false,true)) {
      if (physical) {
        execute(HuntReadModel.install(database,storage.readModel(true)));
        assertThat(storage.readModel(true).ready()).isTrue();
      }
      // The first block precedes the worker window. The crossing remains eligible.
      var before = reader.inspect(start.plusSeconds(1),start.plusSeconds(65),start.plusSeconds(300),
          List.of(target),bindings);
      assertThat(before.limited()).isFalse();
      assertThat(before.scanned()).isEqualTo(20);
      assertThat(before.lastObservationAt()).isEqualTo(start.plusSeconds(15));
      assertThat(before.sources()).containsEntry("SYSLOG:asus",start.plusSeconds(15))
          .containsKey("SECURITY_ROUTER:edge").doesNotContainKey("SYSLOG:forged");
      assertThat(before.matches()).singleElement().satisfies(m -> {
        assertThat(m.priority()).isEqualTo("P3");
        assertThat(m.evidence()).anySatisfy(e -> assertThat(e.kind()).isEqualTo("zeek.conn"));
        assertThat(m.evidence()).noneMatch(e -> e.source().equals("forged") || e.source().equals("wrong-direction"));
      });
      var after = reader.inspect(start.plusSeconds(1),start.plusSeconds(65),start.plusSeconds(3600),
          List.of(target),bindings);
      assertThat(after.matches()).singleElement().satisfies(m -> {
        assertThat(m.priority()).isEqualTo("P2");
        assertThat(m.groupKey()).isEqualTo(before.matches().getFirst().groupKey());
        assertThat(m.evidence()).allMatch(e -> e.id().matches("[0-9a-f]{64}"));
      });
      var late = reader.late(start.plusSeconds(3599),start.plusSeconds(3601),start.plusSeconds(600));
      assertThat(late).isEqualTo(new PriorityHuntTelemetry.LateWindow(start.plusSeconds(47),start.plusSeconds(47)));
    }
    var translated = Map.of("uid","port-nat","id.orig_h",SRC,"id.resp_h",DST,"id.orig_p",50000,
        "id.resp_p",44,"proto","tcp","conn_state","SF","originalDestinationPort",8443);
    add(48,"SECURITY_ROUTER",EDGE,EDGE,"zeek.conn",Map.of("event_id","port-nat","log_family","zeek",
        "raw",Map.of("kind","zeek.conn","source","conn","data",translated)));
    flush();
    var ambiguous = reader.inspect(start,start.plusSeconds(65),start.plusSeconds(3800),List.of(target),bindings);
    assertThat(ambiguous.matches()).singleElement().satisfies(m -> {
      assertThat(m.priority()).isEqualTo("P3");
      assertThat(m.gaps()).anyMatch(gap -> gap.contains("NAT"));
    });
  }

  @Test void directHostConnectionAndNativeNetworkLogonNeedAnUnambiguousBindingAtBothEventTimes() throws Exception {
    for (int i=0;i<10;i++) block("asus",i,440+i);
    wire("SECURITY_ROUTER",EDGE,55,"native","SF",SRC,DST,445);
    add(55,"AGENT",AGENT,"asset","process.network",Map.of("provider","Microsoft-Windows-Sysmon","event_id",3,
        "Initiated","false","Protocol","tcp","SourceIp",SRC,"SourcePort","50000","DestinationIp",DST,
        "DestinationPort","445","dedup_key","inbound"));
    add(57,"AGENT",AGENT,"asset","auth.login.success",Map.of("provider","Microsoft-Windows-Security-Auditing",
        "channel","Security","event_id",4624,"LogonType","3","IpAddress",SRC,"IpPort","50000",
        "outcome","success","TargetUserName","worker","dedup_key","login"));
    flush();
    var result = reader.inspect(start,start.plusSeconds(100),start.plusSeconds(100),List.of(target),bindings);
    assertThat(result.sources()).containsEntry("AGENT_AUTH:"+AGENT,start.plusSeconds(57))
        .containsEntry("AGENT_INBOUND:"+AGENT,start.plusSeconds(55));
    assertThat(result.matches()).singleElement().satisfies(m -> {
      assertThat(m.priority()).isEqualTo("P2");
      assertThat(m.assetUid()).isEqualTo("asset");
      assertThat(m.evidence()).extracting(PriorityHunt.Evidence::kind).contains("auth.login.success","process.network","zeek.conn");
    });
    var authRetry = reader.inspect(start,start.plusSeconds(100),start.plusSeconds(100),List.of(target),bindings,
        "AGENT_AUTH:"+AGENT);
    assertThat(authRetry.matches()).isEqualTo(result.matches());
    assertThat(authRetry.sources()).containsKey("SYSLOG:asus").containsKey("SECURITY_ROUTER:"+EDGE)
        .containsEntry("AGENT_AUTH:"+AGENT,start.plusSeconds(57));
    var expired = reader.inspect(start,start.plusSeconds(100),start.plusSeconds(100),List.of(target),
        List.of(new PriorityHunt.Binding(AGENT,"asset",start,start.plusSeconds(56))));
    assertThat(expired.matches().getFirst().priority()).isEqualTo("P3");
    // 4624 reports the remote address and port. It cannot choose between different local
    // services on a multihomed host when the same client reused its ephemeral port.
    add(56,"AGENT",AGENT,"asset","process.network",Map.of("provider","Microsoft-Windows-Sysmon","event_id",3,
        "Initiated","false","Protocol","tcp","SourceIp",SRC,"SourcePort","50000","DestinationIp","10.1.1.22",
        "DestinationPort","3389","dedup_key","other-local-service"));
    flush();
    var collision = reader.inspect(start,start.plusSeconds(100),start.plusSeconds(100),List.of(target),bindings);
    assertThat(collision.matches().getFirst().priority()).isEqualTo("P3");
    assertThat(collision.matches().getFirst().attribution()).isEqualTo("AMBIGUOUS");
  }

  @Test void anOverflowingSensorCannotHideAnotherGroupOrTurnACopiedAgentAlertIntoTenPorts() throws Exception {
    for (int i=0;i<1030;i++) block("busy",i%50,200+i);
    for (int i=0;i<10;i++) {
      block("quiet",i,200+i);
      add(30+i,"AGENT","ids","sensor-asset","suricata.alert",Map.of("provider","suricata","src_ip",SRC,
          "src_port",50000,"dest_ip",DST,"dest_port",200+i,"proto","TCP","flow_id",42,
          "data",Map.of("alert",Map.of("action","blocked")),"dedup_key","copy-"+i));
      add(40+i,"AGENT","passive-ids","sensor-asset","suricata.alert",Map.of("provider","suricata","src_ip",SRC,
          "src_port",50000,"dest_ip",DST,"dest_port",200+i,"proto","TCP","flow_id",700+i,
          "data",Map.of("alert",Map.of("action","allowed")),"dedup_key","allowed-"+i));
      add(40+i,"AGENT","collector","sensor-asset","system.kernel",Map.of("program","kernel",
          "message","DROP SRC="+SRC+" DST="+DST+" PROTO=TCP SPT=50000 DPT="+(200+i),"dedup_key","forwarded-"+i));
    }
    flush();
    var first = reader.inspect(start,start.plusSeconds(100),start.plusSeconds(300),List.of(),List.of());
    assertThat(first.limited()).isTrue();
    assertThat(first.matches()).singleElement().satisfies(m -> {
      assertThat(m.observer()).isEqualTo("quiet");
      assertThat(m.priority()).isEqualTo("P3");
    });
    for (int i=0;i<10;i++)
      add(50+i,"AGENT","ids","sensor-asset","suricata.drop",Map.of("provider","suricata","src_ip",SRC,
          "src_port",50000,"dest_ip",DST,"dest_port",200+i,"proto","TCP","flow_id",500+i,"dedup_key","drop-"+i));
    flush();
    var after = reader.inspect(start,start.plusSeconds(100),start.plusSeconds(300),List.of(),List.of());
    assertThat(after.matches()).singleElement().satisfies(m -> {
      assertThat(m.observer()).isEqualTo("quiet");
      assertThat(m.priority()).isEqualTo("P2");
      assertThat(m.evidence()).anyMatch(e -> e.source().equals("ids") && e.kind().equals("suricata.drop"));
    });
  }

  @Test void nonTcpDropsDemonstrateAnActiveInputWithoutCreatingAPortScan() throws Exception {
    block("asus",5,5353).put("message","DROP IN=eth0 OUT= SRC="+SRC+" DST="+DST+" PROTO=UDP SPT=5353 DPT=5353");
    flush();
    var snapshot=reader.inspect(start,start.plusSeconds(60),start.plusSeconds(60),List.of(),List.of());
    assertThat(snapshot.scanned()).isOne();
    assertThat(snapshot.lastObservationAt()).isEqualTo(start.plusSeconds(5));
    assertThat(snapshot.matches()).isEmpty();
    assertThat(snapshot.limited()).isFalse();
  }

  @Test void retryReachesTheRequestedSyslogBehindTheGlobalPairLimitAndRetainsOtherSensorsProof() throws Exception {
    // Each of these source pairs has ten ports over the whole slice, but no five-minute pattern.
    for (int i = 0; i < 64; i++) {
      String sensor = "background-"+i;
      for (int p = 0; p < 10; p++) block(sensor,70*p,400+p);
    }
    String selected = "zz-router'1";
    for (int i = 0; i < 10; i++) {
      block(selected,i,1000+i);
      wire("SECURITY_ROUTER",EDGE,30+i,"verified-"+i,"REJ",SRC,DST,1000+i);
    }
    flush();
    Instant until = start.plusSeconds(700);
    var global = reader.inspect(start,until,until,List.of(),List.of());
    assertThat(global.limited()).isTrue();
    assertThat(global.matches()).isEmpty();
    var retry = reader.inspect(start,until,until,List.of(),List.of(),"SYSLOG:"+selected);
    assertThat(retry.limited()).isFalse();
    assertThat(retry.scanned()).isEqualTo(10);
    assertThat(retry.lastObservationAt()).isEqualTo(start.plusSeconds(9));
    assertThat(retry.sources()).containsOnlyKeys("SYSLOG:"+selected,"SECURITY_ROUTER:"+EDGE);
    assertThat(retry.matches()).singleElement().satisfies(m -> {
      assertThat(m.observer()).isEqualTo(selected);
      assertThat(m.priority()).isEqualTo("P2");
      assertThat(m.evidence()).anyMatch(e -> e.source().equals(EDGE) && e.relation().equals("DIRECT"));
    });
    var missing = reader.inspect(start,until,until,List.of(),List.of(),"SYSLOG:absent");
    assertThat(missing.matches()).isEmpty();
    assertThat(missing.sources()).containsOnlyKeys("SECURITY_ROUTER:"+EDGE);
    assertThat(missing.scanned()).isZero();
  }

  @Test void authenticatedRetryReportsTheSelectedInputBeyondTheStatusListingLimit() throws Exception {
    for (int i = 0; i < 256; i++)
      wire("SECURITY_ROUTER","edge-"+i,30,"conn-"+i,"SF",SRC,DST,443);
    wire("SECURITY_ROUTER","target",1,"target-conn","SF",SRC,DST,443);
    flush();
    Instant until = start.plusSeconds(60);
    var global = reader.inspect(start,until,until,List.of(),List.of());
    assertThat(global.limited()).isTrue();
    assertThat(global.sources()).doesNotContainKey("SECURITY_ROUTER:target");
    var retry = reader.inspect(start,until,until,List.of(),List.of(),"SECURITY_ROUTER:target");
    assertThat(retry.sources()).containsEntry("SECURITY_ROUTER:target",start.plusSeconds(1));
    assertThat(retry.limited()).isFalse();
    assertThat(retry.matches()).isEmpty();
  }

  private Map<String,Object> block(String sensor,int second,int port) {
    String msg = "DROP IN=eth0 OUT= SRC="+SRC+" DST="+DST+" LEN=52 PROTO=TCP SPT=50000 DPT="+port;
    return add(second,"SYSLOG",sensor,sensor,"syslog.message", Map.of("provider","asuswrt","program","kernel",
        "transport","udp","authenticated",false,"source_ip",sensor,"message",msg,"raw","kernel: "+msg));
  }

  private Map<String,Object> wire(String type,String sensor,int second,String uid,String state,String src,String dst,int dport) {
    var nativeRow = Map.of("uid",uid,"id.orig_h",src,"id.resp_h",dst,"id.orig_p",50000,"id.resp_p",dport,
        "proto","tcp","conn_state",state);
    return add(second,type,sensor,sensor,"zeek.conn",Map.of("event_id","ev-"+uid,"log_family","zeek",
        "raw", Map.of("kind","zeek.conn","source","conn","data",nativeRow)));
  }

  private Map<String,Object> add(int second,String sourceType,String source,String asset,String kind,Map<String,?> fields) {
    var envelope = new HashMap<String,Object>(fields);
    envelope.put("stored_at",start.plusSeconds(second).toString());
    var row = new HashMap<String,Object>(Map.of("source_type",sourceType,"source_id",source,
        "observed_at",start.plusSeconds(second).toString().replace('T',' ').replace("Z",""),
        "asset_uid",asset,"event_type",kind,"event_json",envelope));
    pending.add(row);
    return envelope;
  }

  private void flush() throws Exception {
    var body = new StringBuilder("INSERT INTO " + database + ".manager_events FORMAT JSONEachRow\n");
    for (var row : pending) {
      row.put("event_json",json.writeValueAsString(row.get("event_json")));
      body.append(json.writeValueAsString(row)).append('\n');
    }
    execute(body.toString());
    pending.clear();
  }

  private void execute(String sql) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(45))
        .header("X-ClickHouse-User","huntqa").header("X-ClickHouse-Key","huntqa-local-only")
        .POST(HttpRequest.BodyPublishers.ofString(sql)).build();
    var response = http.send(request,HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
  }
}
