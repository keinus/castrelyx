package org.keinus.logparser.domain.input.model.snmp;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.keinus.logparser.domain.configuration.model.InputAdapterConfig;
import org.snmp4j.*;
import org.snmp4j.mp.StatusInformation;
import org.snmp4j.smi.*;

class SnmpDiscoveryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String USER = "discovery-user", AUTH = "discovery-auth", PRIV = "discovery-priv";

    @ParameterizedTest @ValueSource(strings = {"1", "2c", "3"})
    void discoversAndPollsStandardObjectsWithoutMibOrOidList(String version) throws Exception {
        try (Agent agent = new Agent()) {
            agent.interfaceRow(7, "eth7");
            agent.put("1.3.6.1.2.1.25.3.3.1.2.196608", new Integer32(23));
            agent.put("1.3.6.1.2.1.25.2.2.0", new Integer32(8192));
            agent.put("1.3.6.1.2.1.25.2.3.1.3.31", new OctetString("/data"));
            agent.put("1.3.6.1.2.1.25.2.3.1.4.31", new Integer32(4096));
            agent.put("1.3.6.1.2.1.25.2.3.1.5.31", new Integer32(1000));
            agent.put("1.3.6.1.2.1.25.2.3.1.6.31", new Integer32(200));
            InputAdapterConfig config = input(agent, version, Map.of());
            try (SnmpInputAdapter adapter = new SnmpInputAdapter(config)) {
                JsonNode payload = JSON.readTree(adapter.run().getOriginalText());
                assertEquals("success", payload.path("poll_status").asText(), payload.toPrettyString());
                assertEquals("switch-test", payload.at("/metrics/sysName/value").asText());
                assertEquals(23, payload.at("/metrics/hrProcessorLoad_196608/value").asInt());
                assertEquals(8192, payload.at("/metrics/hrMemorySize/value").asInt());
                assertEquals(200, payload.at("/metrics/hrStorageUsed_31/value").asInt());
                assertEquals("7", payload.at("/discovery/interfaces/0/if_index").asText());
                assertEquals("eth7", payload.at("/discovery/interfaces/0/name").asText());
                assertEquals("uplink", payload.at("/discovery/interfaces/0/alias").asText());
                assertTrue(payload.at("/discovery/oid_count").asInt() >= 10);
                assertTrue(agent.types.contains(version.equals("1") ? PDU.GETNEXT : PDU.GETBULK));
                assertFalse(agent.types.contains(PDU.SET));
                if (!version.equals("1")) assertEquals("18446744073709551615", payload.at("/metrics/ifHCInOctets_7/value").asText());
                assertFalse(payload.toString().contains(AUTH));
                assertFalse(payload.toString().contains(PRIV));
            }
        }
    }

    @Test void cachesPerTargetAndRefreshesAddedAndRemovedInterfaces() throws Exception {
        try (Agent first = new Agent(); Agent second = new Agent()) {
            first.interfaceRow(7, "eth7"); second.interfaceRow(42, "wan42");
            var one = target(first, "2c"); var two = target(second, "2c");
            AtomicLong now = new AtomicLong(10000);
            try (SnmpPollClient client = new SnmpPollClient(List.of(one, two), options(Map.of("profile", "network", "rediscoveryIntervalMs", 1000)), now::get)) {
                assertTrue(client.get(one, List.of(), 500, 0).containsKey("ifName_7"));
                assertTrue(client.get(two, List.of(), 500, 0).containsKey("ifName_42"));
                int walks = Collections.frequency(first.types, PDU.GETBULK);
                first.interfaceRow(9, "eth9");
                assertFalse(client.get(one, List.of(), 500, 0).containsKey("ifName_9"));
                assertEquals(walks, Collections.frequency(first.types, PDU.GETBULK));
                first.data.keySet().removeIf(oid -> oid.toDottedString().startsWith("1.3.6.1.2.1.2.2.1.") && oid.last() == 7 || oid.toDottedString().startsWith("1.3.6.1.2.1.31.1.1.1.") && oid.last() == 7);
                now.addAndGet(1001);
                var refreshed = client.get(one, List.of(), 500, 0);
                assertTrue(refreshed.containsKey("ifName_9")); assertFalse(refreshed.containsKey("ifName_7"));
                assertEquals("42", JSON.valueToTree(client.discovery(two)).at("/interfaces/0/if_index").asText());
            }
        }
    }

    @Test void fallsBackToGetNextAndSplitsOversizeGetRequests() throws Exception {
        try (Agent agent = new Agent()) {
            agent.rejectBulk = true;
            agent.maxGetSize = 4;
            for (int index = 1; index <= 20; index++) agent.interfaceRow(index, "eth" + index);
            var target = target(agent, "2c");
            try (SnmpPollClient client = new SnmpPollClient(List.of(target), options(Map.of("profile", "network")))) {
                var values = client.get(target, List.of(), 500, 0);
                assertTrue(values.containsKey("ifName_20"));
                assertEquals(20, ((List<?>) client.discovery(target).get("interfaces")).size());
                assertTrue(agent.types.contains(PDU.GETBULK)); assertTrue(agent.types.contains(PDU.GETNEXT));
                assertTrue(agent.oversizeGets > 0);
            }
        }
    }

    @Test void reducesBulkRepetitionsOnTooBig() throws Exception {
        try (Agent agent = new Agent()) {
            agent.maxBulkSize = 2;
            for (int index = 1; index <= 8; index++) agent.interfaceRow(index, "eth" + index);
            var target = target(agent, "2c");
            try (SnmpPollClient client = new SnmpPollClient(List.of(target), options(Map.of("profile", "network")))) {
                assertTrue(client.get(target, List.of(), 500, 0).containsKey("ifName_8"));
                assertTrue(agent.oversizeBulks > 0);
            }
        }
    }

    @Test void boundsDiscoveredOidsAndReportsPartialInsteadOfSilentTruncation() throws Exception {
        try (Agent agent = new Agent()) {
            var target = target(agent, "2c");
            try (SnmpPollClient client = new SnmpPollClient(List.of(target), options(Map.of("maxDiscoveredOids", 1)))) {
                assertEquals(1, client.get(target, List.of(), 500, 0).size());
                assertEquals("partial", client.discovery(target).get("status"));
                assertTrue(client.discovery(target).get("warnings").toString().contains("maxDiscoveredOids"));
            }
        }
    }

    @Test void terminatesOnNonIncreasingOidsAndRequestLimits() throws Exception {
        try (Agent agent = new Agent()) {
            agent.repeatOid = true;
            var target = target(agent, "2c");
            try (SnmpPollClient client = new SnmpPollClient(List.of(target), options(Map.of("maxWalkRequests", 2)))) {
                IOException failure = assertThrows(IOException.class, () -> client.get(target, List.of(), 500, 0));
                assertTrue(failure.getMessage().contains("Non-increasing"));
                assertEquals(2, agent.types.size());
            }
        }
    }

    @Test void failedRefreshRetainsPreviousInterfacesAndRetriesNextPoll() throws Exception {
        try (Agent agent = new Agent()) {
            agent.interfaceRow(7, "eth7");
            var target = target(agent, "2c"); AtomicLong now = new AtomicLong(10000);
            try (SnmpPollClient client = new SnmpPollClient(List.of(target), options(Map.of("rediscoveryIntervalMs", 1000)), now::get)) {
                client.get(target, List.of(), 500, 0);
                agent.repeatOid = true; now.addAndGet(1001);
                assertTrue(client.get(target, List.of(), 500, 0).containsKey("ifName_7"));
                assertEquals("partial", client.discovery(target).get("status"));
                agent.repeatOid = false; agent.interfaceRow(9, "eth9");
                assertTrue(client.get(target, List.of(), 500, 0).containsKey("ifName_9"));
                assertEquals("success", client.discovery(target).get("status"));
            }
        }
    }

    @Test void manualConfigurationNeverWalksAndAutomaticCustomOidsKeepTheirNames() throws Exception {
        try (Agent agent = new Agent()) {
            var target = target(agent, "2c");
            var oid = new SnmpInputAdapter.SnmpOid("custom_name", "1.3.6.1.2.1.1.5.0");
            try (SnmpPollClient manual = new SnmpPollClient(List.of(target))) {
                assertEquals(Set.of("custom_name"), manual.get(target, List.of(oid), 500, 0).keySet());
                assertEquals(List.of(PDU.GET), agent.types);
            }
            try (SnmpPollClient auto = new SnmpPollClient(List.of(target), options(Map.of("profile", "system")))) {
                var values = auto.get(target, List.of(oid), 500, 0);
                assertTrue(values.containsKey("custom_name")); assertFalse(values.containsKey("sysName"));
            }
            try (SnmpPollClient manual = new SnmpPollClient(List.of(target))) {
                var alias = new SnmpInputAdapter.SnmpOid("second_name", oid.oid());
                assertEquals(Set.of("custom_name", "second_name"), manual.get(target, List.of(oid, alias), 500, 0).keySet());
            }
        }
    }

    @Test void timesOutAnUnresponsiveDeviceWithinTheWholeDiscoveryBudget() throws Exception {
        try (Agent agent = new Agent()) {
            agent.dropRequests = true;
            var target = target(agent, "2c");
            try (SnmpPollClient client = new SnmpPollClient(List.of(target), options(Map.of("discoveryTimeoutMs", 200)))) {
                assertTimeout(java.time.Duration.ofSeconds(3), () ->
                    assertThrows(IOException.class, () -> client.get(target, List.of(), 5000, 100)));
                assertTrue(agent.types.size() <= 12, "At most initial send + five retries for bulk and fallback, within the whole deadline");
            }
        }
    }

    @Test void v1MissingInstanceDoesNotDiscardTheOtherGetValues() throws Exception {
        try (Agent agent = new Agent()) {
            var target = target(agent, "1");
            try (SnmpPollClient client = new SnmpPollClient(List.of(target))) {
                var result = client.get(target, List.of(new SnmpInputAdapter.SnmpOid("missing", "1.3.6.1.2.1.1.99.0"),
                        new SnmpInputAdapter.SnmpOid("device", "1.3.6.1.2.1.1.5.0")), 500, 0);
                assertEquals("noSuchInstance", JSON.valueToTree(result).at("/missing/status").asText());
                assertEquals("switch-test", JSON.valueToTree(result).at("/device/value").asText());
            }
        }
    }

    private static SnmpDiscoveryConfig options(Map<String, Object> extra) {
        Map<String, Object> map = new HashMap<>(extra); map.put("collectionMode", "auto"); map.putIfAbsent("discoveryTimeoutMs", 2000);
        return SnmpDiscoveryConfig.from(JSON.valueToTree(map));
    }
    private static InputAdapterConfig input(Agent agent, String version, Map<String, Object> extra) throws Exception {
        var params = new HashMap<String, Object>(extra);
        params.put("targets", List.of(Map.of("host", "127.0.0.1", "port", agent.port())));
        params.put("version", version); params.put("community", "test-community");
        params.put("discoveryTimeoutMs", 2000);
        params.put("securityName", USER); params.put("authPassphrase", AUTH); params.put("privPassphrase", PRIV);
        InputAdapterConfig input = new InputAdapterConfig(); input.setType("snmp"); input.setMessagetype("auto-snmp");
        input.setTimeoutMs(500); input.setConfigParams(JSON.writeValueAsString(params));
        return input;
    }
    private static SnmpInputAdapter.SnmpTarget target(Agent agent, String version) {
        return new SnmpInputAdapter.SnmpTarget("test", "127.0.0.1", agent.port(), "test-community", version,
                USER, "authPriv", "SHA256", AUTH, null, "AES128", PRIV, null);
    }

    private static final class Agent implements AutoCloseable {
        final SnmpSession session = SnmpSession.client();
        final NavigableMap<OID, Variable> data = new java.util.concurrent.ConcurrentSkipListMap<>();
        final List<Integer> types = new CopyOnWriteArrayList<>();
        volatile boolean rejectBulk, repeatOid, dropRequests;
        volatile int maxGetSize = 32, maxBulkSize = 100, oversizeGets, oversizeBulks;
        Agent() throws Exception {
            session.addUser(SnmpSecurity.read(JSON.valueToTree(Map.of("securityName", USER, "authPassphrase", AUTH,
                    "privPassphrase", PRIV, "securityLevel", "authPriv", "authProtocol", "SHA256", "privProtocol", "AES128")), null, true), null);
            put("1.3.6.1.2.1.1.1.0", new OctetString("test device"));
            put("1.3.6.1.2.1.1.3.0", new TimeTicks(12345));
            put("1.3.6.1.2.1.1.5.0", new OctetString("switch-test"));
            session.snmp.addCommandResponder(new CommandResponder() {
                @Override public <A extends Address> void processPdu(CommandResponderEvent<A> event) {
                    PDU request = event.getPDU(); int type = request.getType();
                    if (type != PDU.GET && type != PDU.GETNEXT && type != PDU.GETBULK) return;
                    types.add(type);
                    if (dropRequests) return;
                    PDU response = (PDU) request.clone(); response.setType(PDU.RESPONSE);
                    response.clear(); response.setRequestID(request.getRequestID());
                    response.setErrorStatus(PDU.noError); response.setErrorIndex(0);
                    if (type == PDU.GETBULK && rejectBulk) response.setErrorStatus(PDU.genErr);
                    else if (type == PDU.GETBULK && request.getMaxRepetitions() > maxBulkSize) {
                        oversizeBulks++; response.setErrorStatus(PDU.tooBig);
                    } else if (type == PDU.GET && request.size() > maxGetSize) {
                        oversizeGets++; response.setErrorStatus(PDU.tooBig);
                    } else if (type == PDU.GET) {
                        for (VariableBinding binding : request.getVariableBindings()) {
                            if (event.getMessageProcessingModel() == 0 && !data.containsKey(binding.getOid())) {
                                response.setErrorStatus(PDU.noSuchName);
                                response.setErrorIndex(response.size() + 1);
                                break;
                            }
                            response.add(new VariableBinding(binding.getOid(), data.getOrDefault(binding.getOid(), Null.noSuchInstance)));
                        }
                    } else {
                        OID cursor = request.get(0).getOid();
                        int count = type == PDU.GETBULK ? request.getMaxRepetitions() : 1;
                        for (int i = 0; i < count; i++) {
                            var next = repeatOid ? Map.entry(cursor, (Variable) new Integer32(1)) : data.higherEntry(cursor);
                            while (event.getMessageProcessingModel() == 0 && next != null && next.getValue() instanceof Counter64)
                                next = data.higherEntry(next.getKey());
                            if (next == null) {
                                if (event.getMessageProcessingModel() == 0) { response.setErrorStatus(PDU.noSuchName); response.setErrorIndex(1); }
                                else response.add(new VariableBinding(cursor, Null.endOfMibView));
                                break;
                            }
                            response.add(new VariableBinding(next.getKey(), next.getValue())); cursor = next.getKey();
                        }
                    }
                    try {
                        event.getMessageDispatcher().returnResponsePdu(event.getMessageProcessingModel(), event.getSecurityModel(),
                                event.getSecurityName(), event.getSecurityLevel(), response, event.getMaxSizeResponsePDU(),
                                event.getStateReference(), new StatusInformation());
                        event.setProcessed(true);
                    } catch (Exception e) { throw new IllegalStateException(e); }
                }
            });
            session.listen();
        }
        int port() { return session.transport.getListenAddress().getPort(); }
        void put(String oid, Variable value) { data.put(new OID(oid), value); }
        void interfaceRow(int index, String name) {
            put("1.3.6.1.2.1.2.2.1.1." + index, new Integer32(index));
            put("1.3.6.1.2.1.2.2.1.2." + index, new OctetString("Port " + index));
            put("1.3.6.1.2.1.31.1.1.1.1." + index, new OctetString(name));
            put("1.3.6.1.2.1.31.1.1.1.6." + index, new Counter64(-1L));
            put("1.3.6.1.2.1.31.1.1.1.18." + index, new OctetString("uplink"));
        }
        @Override public void close() throws Exception { session.close(); }
    }
}
