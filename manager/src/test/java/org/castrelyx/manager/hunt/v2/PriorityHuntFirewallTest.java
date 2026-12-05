package org.castrelyx.manager.hunt.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.castrelyx.manager.hunt.v2.FirewallAccessDetector.Role.*;

import java.time.Instant;
import java.util.*;
import org.castrelyx.manager.asset.Asset;
import org.castrelyx.manager.asset.AssetType;
import org.junit.jupiter.api.Test;

class PriorityHuntFirewallTest {
  private static final Instant START = Instant.parse("2026-11-01T13:04:55Z");
  private static final String SRC = "203.0.113.15", DST = "10.8.0.20", BOX = "box";
  private final FirewallAccessDetector.Scope scope = new FirewallAccessDetector.Scope("asus", SRC, DST);
  private final Asset asset = new Asset(1,BOX,"Host",AssetType.WINDOWS_SERVER,DST,"","","",START,START);
  private final List<PriorityHunt.Binding> bindings = List.of(new PriorityHunt.Binding("agent", BOX, START.minusSeconds(60)));

  @Test void crossingClockBucketsIncludesFiveMinuteBoundaryAndRetransmitsAndRepeatedPortsCannotQualify() {
    var seeds = drops();
    var last = seeds.removeLast();
    seeds.add(event(BLOCK, "repeated-port",300,"asus",1008,0));
    seeds.add(seeds.getFirst());
    assertThat(matches(seeds,List.of(),600)).isEmpty();
    seeds.add(event(BLOCK,last.id(),301,"asus",1009,0));
    assertThat(matches(seeds,List.of(),600)).isEmpty();
    seeds.removeLast();
    seeds.add(event(BLOCK,last.id(),300,"asus",1009,0));
    var observation = matches(seeds,List.of(),600).getFirst();
    assertThat(observation.priority()).isEqualTo("P3");
    assertThat(observation.title()).isEqualTo("포트 스캔 의심 · 방화벽 차단");
    assertThat(observation.detectionKind()).isEqualTo("FIREWALL_ACCESS");
    assertThat(observation.firstSeenAt()).isEqualTo(START);
    assertThat(observation.flowIds()).doesNotHaveDuplicates();
    assertThat(observation.evidence()).anySatisfy(e -> assertThat(e.summary()).contains("UDP"));
    assertThat(observation.reasons()).anySatisfy(r -> assertThat(r).contains("30분"));
  }

  @Test void requiresOneAuthenticatedSensorAndTenOriginalPortsInAnotherSlidingWindow() {
    var follow = new ArrayList<FirewallAccessDetector.Event>();
    for (int i=0; i<10; i++) follow.add(event(PROBE,"probe"+i,50+i,i==9 ? "other" : "edge",1000+i,51810));
    assertThat(matches(drops(),follow,2200).getFirst().priority()).isEqualTo("P3");
    follow.add(event(PROBE,"different-service",65,"edge",1100,51810));
    follow.add(event(PROBE,"slow-probe",400,"edge",1009,51810));
    assertThat(matches(drops(),follow,2200).getFirst().priority()).isEqualTo("P3");
    follow.add(event(PROBE,"last-probe",61,"edge",1009,51810));
    var corroborated = matches(drops(),follow,2200).getFirst();
    assertThat(corroborated.priority()).isEqualTo("P2");
    assertThat(corroborated.title()).isEqualTo("포트 스캔 의심");
    assertThat(corroborated.assetUid()).isNull();
    assertThat(corroborated.evidence()).anyMatch(e -> e.source().equals("edge"));
    Collections.reverse(follow);
    assertThat(matches(drops(),follow,2200)).containsExactly(corroborated);
  }

  @Test void oneEstablishedConnectionIsContextAndCannotBePromotedBySourceIpAloneOrAnotherHost() {
    var wire = event(CONNECTION,"connection",60,"edge",1004,58321);
    var wrongPort = event(LOGIN,"wrong-port",62,"agent",0,58322);
    var host = event(HOST,"inbound",60,"agent",1004,58321);
    var login = event(LOGIN,"login",62,"agent",0,58321);
    var other = event(LOGIN,"unbound-agent",63,"unbound",0,58321);
    var observation = matches(drops(),List.of(wire),2200).getFirst();
    assertThat(observation.priority()).isEqualTo("P3");
    assertThat(observation.evidence()).anyMatch(e -> e.id().equals("connection") && e.relation().equals("CONTEXT"));
    assertThat(matches(drops(),List.of(wire, wrongPort,host,other),2200).getFirst().priority()).isEqualTo("P3");
    var result = matches(drops(),List.of(host,login,wire),2200).getFirst();
    assertThat(result.groupKey()).isEqualTo(observation.groupKey());
    assertThat(result.priority()).isEqualTo("P2");
    assertThat(result.title()).isEqualTo("포트 스캔 의심 · 이후 로그인 성공");
    assertThat(result.assetUid()).isEqualTo(BOX);
    assertThat(result.evidence()).extracting(PriorityHunt.Evidence::id).contains("connection","inbound","login");
    var reused = event(CONNECTION,"reused-tuple",61,"edge",1004,58321);
    assertThat(matches(drops(),List.of(host,login,wire,reused),2200).getFirst().priority()).isEqualTo("P3");
  }

  @Test void natConflictAndTheEndOfTheFollowUpWindowStayVisible() {
    var wire = event(CONNECTION,"nat",60,"edge",1004,58321);
    var nat = new FirewallAccessDetector.Event(wire.id(),wire.at(),wire.source(),wire.sensor(),wire.kind(),
        wire.role(),wire.src(),wire.dst(),wire.sport(),wire.dport(),wire.wireId(),wire.asset(),true);
    var result = matches(drops(),List.of(nat,event(HOST,"in",60,"agent",1004,58321),
        event(LOGIN,"ok",61,"agent",0,58321)),2200).getFirst();
    assertThat(result.priority()).isEqualTo("P3");
    assertThat(result.gaps()).anySatisfy(g -> assertThat(g).contains("NAT"));
    assertThat(result.reasons()).anySatisfy(r -> assertThat(r).contains("종료"));
    var late = event(CONNECTION,"late",1850,"edge",1004,58321);
    assertThat(matches(drops(),List.of(late),2300).getFirst().evidence()).noneMatch(e -> e.id().equals("late"));
  }

  @Test void twoBoundReceiversForTheSameSocketCannotEstablishOneDestinationAsset() {
    var wire=event(CONNECTION,"wire",60,"edge",1004,58900);
    var host=event(HOST,"local",60,"agent",1004,58900);
    var other=new FirewallAccessDetector.Event("other",host.at(),"AGENT","agent2","process.network",
        HOST,SRC,DST,58900,1004,"other","second-asset",false);
    var secondAsset = new Asset(2,"second-asset","Second",AssetType.WINDOWS_SERVER,DST,"","","",START,START);
    var matches=FirewallAccessDetector.detect(scope,drops(),List.of(wire,host,other,event(LOGIN,"login",62,"agent",0,58900)),
        START,START.plusSeconds(100),START.plusSeconds(300),List.of(asset,secondAsset),
        List.of(bindings.getFirst(),new PriorityHunt.Binding("agent2","second-asset",START)),false);
    assertThat(matches).singleElement().satisfies(m -> {
      assertThat(m.priority()).isEqualTo("P3");
      assertThat(m.attribution()).isEqualTo("AMBIGUOUS");
      assertThat(m.candidateAssets()).containsExactlyInAnyOrder(BOX,"second-asset");
    });
  }

  private List<PriorityHunt.Match> matches(List<FirewallAccessDetector.Event> seeds,List<FirewallAccessDetector.Event> follow,int now) {
    return FirewallAccessDetector.detect(scope,seeds,follow,START,START.plusSeconds(602),START.plusSeconds(now),
        List.of(asset),bindings,false);
  }

  private ArrayList<FirewallAccessDetector.Event> drops() {
    var rows = new ArrayList<FirewallAccessDetector.Event>();
    for (int i=0;i<10;i++) rows.add(event(BLOCK,"drop"+i,i,"asus",1000+i,51234));
    return rows;
  }

  private FirewallAccessDetector.Event event(FirewallAccessDetector.Role role,String id,long second,String sensor,int port,int sourcePort) {
    String source = switch (role) { case BLOCK -> "SYSLOG"; case HOST, LOGIN -> "AGENT"; default -> "SECURITY_ROUTER"; };
    String kind = switch (role) { case BLOCK -> "syslog.message"; case HOST -> "process.network"; case LOGIN -> "auth.login.success"; default -> "zeek.conn"; };
    return new FirewallAccessDetector.Event(id,START.plusSeconds(second),source,sensor,kind,role,SRC,
        role==LOGIN ? "" : DST,sourcePort,port,id,source.equals("AGENT") ? BOX : "", false);
  }
}
