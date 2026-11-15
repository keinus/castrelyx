package org.keinus.logparser.domain.input.model.snmp;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.snmp4j.*;
import org.snmp4j.event.ResponseEvent;
import org.snmp4j.mp.SnmpConstants;
import org.snmp4j.smi.*;
import org.keinus.logparser.domain.input.model.snmp.SnmpInputAdapter.SnmpOid;
import org.keinus.logparser.domain.input.model.snmp.SnmpInputAdapter.SnmpTarget;

/** Each target owns its session, credentials, and discovered instances. */
final class SnmpPollClient implements SnmpInputAdapter.SnmpClient, java.io.Closeable {
    private final Map<SnmpTarget, SnmpSession> sessions = new LinkedHashMap<>();
    private final Map<SnmpTarget, Discovery> discoveries = new ConcurrentHashMap<>();
    private final Map<SnmpTarget, Map<String, Object>> summaries = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final SnmpDiscoveryConfig config;
    private final LongSupplier clock;
    private record Discovery(List<SnmpOid> oids, long discoveredAt, long refreshAt, List<String> warnings) {}

    SnmpPollClient(List<SnmpTarget> targets) throws IOException {
        this(targets, new SnmpDiscoveryConfig(false, "standard", 900000, 25, 4096, 30000, 256));
    }
    SnmpPollClient(List<SnmpTarget> targets, SnmpDiscoveryConfig config) throws IOException {
        this(targets, config, System::currentTimeMillis);
    }
    SnmpPollClient(List<SnmpTarget> targets, SnmpDiscoveryConfig config, LongSupplier clock) throws IOException {
        this.config = config;
        this.clock = clock;
        try {
            for (SnmpTarget target : targets) {
                SnmpSecurity.version(target.version());
                if (sessions.containsKey(target)) continue;
                SnmpSession session = SnmpSession.client();
                sessions.put(target, session);
                if (target.isVersion3()) session.addUser(SnmpSecurity.read(new ObjectMapper().valueToTree(target), null, true), null);
                session.listen();
            }
        } catch (Exception e) {
            close();
            throw new IOException("Cannot initialize SNMP polling sessions", e);
        }
    }

    @Override public Map<String, Object> get(SnmpTarget target, List<SnmpOid> manualOids, int timeoutMs, int retries) throws IOException {
        checkOpen();
        Discovery discovery = config.enabled() ? discover(target, timeoutMs, retries) : null;
        List<SnmpOid> selected = new ArrayList<>(manualOids);
        // Explicit OIDs supplement a profile and keep their names on overlap.
        var explicitIds = new HashSet<>(manualOids.stream().map(oid -> new OID(oid.oid())).toList());
        if (discovery != null) discovery.oids().stream().filter(oid -> !explicitIds.contains(new OID(oid.oid()))).forEach(selected::add);
        List<SnmpOid> oids = uniqueNames(selected);
        Map<String, Object> metrics = new LinkedHashMap<>();
        Budget budget = discovery == null ? null : new Budget(config.timeoutMs(), Integer.MAX_VALUE);
        for (int from = 0; from < oids.size(); from += 32)
            readBatch(target, oids.subList(from, Math.min(from + 32, oids.size())), timeoutMs, retries, budget, metrics);
        if (discovery != null) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("profile", config.profile());
            summary.put("status", discovery.warnings().isEmpty() ? "success" : "partial");
            summary.put("discovered_at", Instant.ofEpochMilli(discovery.discoveredAt()).toString());
            summary.put("oid_count", discovery.oids().size());
            summary.put("interfaces", SnmpCollectionProfile.interfaces(metrics));
            summary.put("warnings", discovery.warnings());
            summaries.put(target, summary);
            if (metrics.values().stream().anyMatch(value -> value instanceof Map<?, ?> m && !"success".equals(m.get("status"))))
                discoveries.put(target, new Discovery(discovery.oids(), discovery.discoveredAt(), 0, discovery.warnings()));
        }
        return metrics;
    }
    @Override public Map<String, Object> discovery(SnmpTarget target) { return summaries.getOrDefault(target, Map.of()); }

    private Discovery discover(SnmpTarget target, int timeoutMs, int retries) throws IOException {
        long now = clock.getAsLong();
        Discovery previous = discoveries.get(target);
        if (previous != null && now < previous.refreshAt()) return previous;
        Map<OID, SnmpOid> found = new LinkedHashMap<>();
        List<String> warnings = new ArrayList<>();
        Budget budget = new Budget(config.timeoutMs(), config.maxRequests());
        for (SnmpCollectionProfile.Subtree subtree : SnmpCollectionProfile.subtrees(config.profile())) {
            try { walk(target, subtree, timeoutMs, retries, budget, found); }
            catch (InterruptedIOException e) { throw e; }
            catch (IOException e) {
                warnings.add(subtree.oid() + ": " + e.getMessage());
                if (budget.exhausted() || found.size() >= config.maxDiscoveredOids()) break;
            }
        }
        if (found.isEmpty() && previous == null)
            throw new IOException("No readable OIDs discovered for profile " + config.profile() +
                    (warnings.isEmpty() ? "; check device support and read access" : ": " + String.join("; ", warnings)));
        // A failed refresh must not delete known interfaces. Retry on the next poll.
        Discovery next = previous != null && (!warnings.isEmpty() || found.isEmpty())
                ? new Discovery(previous.oids(), previous.discoveredAt(), now, warnings.isEmpty() ? List.of("No readable OIDs on refresh; retained previous discovery") : List.copyOf(warnings))
                : new Discovery(List.copyOf(found.values()), now, warnings.isEmpty() ? now + config.rediscoveryIntervalMs() : now, List.copyOf(warnings));
        discoveries.put(target, next);
        return next;
    }

    private void walk(SnmpTarget target, SnmpCollectionProfile.Subtree subtree, int timeoutMs, int retries,
                      Budget budget, Map<OID, SnmpOid> found) throws IOException {
        OID root = new OID(subtree.oid()), cursor = root;
        boolean bulk = SnmpSecurity.version(target.version()) != SnmpConstants.version1;
        int repetitions = config.maxRepetitions();
        while (true) {
            checkOpen();
            PDU request = pdu(target, bulk ? PDU.GETBULK : PDU.GETNEXT);
            request.add(new VariableBinding(cursor));
            if (bulk) { request.setNonRepeaters(0); request.setMaxRepetitions(repetitions); }
            PDU response;
            try { response = exchange(target, request, timeoutMs, retries, budget); }
            catch (NoResponseException e) {
                if (!bulk) throw e;
                bulk = false;
                continue;
            }
            if (response.getErrorStatus() == PDU.noSuchName) return;
            if (bulk && response.getErrorStatus() == PDU.tooBig) {
                if (repetitions > 1) repetitions = Math.max(1, repetitions / 2);
                else bulk = false;
                continue;
            }
            if (bulk && response.getErrorStatus() == PDU.genErr) { bulk = false; continue; }
            if (response.getErrorStatus() != PDU.noError) throw new IOException(response.getErrorStatusText());
            if (response.size() == 0) {
                if (bulk) { bulk = false; continue; }
                throw new IOException("Empty WALK response");
            }
            for (VariableBinding binding : response.getVariableBindings()) {
                if (binding.isException() || !binding.getOid().startsWith(root)) return;
                if (binding.getOid().compareTo(cursor) <= 0) throw new IOException("Non-increasing WALK OID: " + binding.getOid());
                cursor = binding.getOid();
                String name = subtree.metricName(cursor);
                if (name == null || SnmpSecurity.version(target.version()) == SnmpConstants.version1 && binding.getVariable() instanceof Counter64) continue;
                if (!found.containsKey(cursor) && found.size() >= config.maxDiscoveredOids())
                    throw new IOException("maxDiscoveredOids reached (" + config.maxDiscoveredOids() + ")");
                found.put(cursor, new SnmpOid(name, cursor.toDottedString()));
            }
        }
    }

    private void readBatch(SnmpTarget target, List<SnmpOid> oids, int timeoutMs, int retries,
                           Budget budget, Map<String, Object> metrics) throws IOException {
        if (oids.isEmpty()) return;
        PDU request = pdu(target, PDU.GET);
        oids.forEach(oid -> request.add(new VariableBinding(new OID(oid.oid()))));
        PDU response = exchange(target, request, timeoutMs, retries, budget);
        if (response.getErrorStatus() == PDU.tooBig && oids.size() > 1) {
            int half = oids.size() / 2;
            readBatch(target, oids.subList(0, half), timeoutMs, retries, budget, metrics);
            readBatch(target, oids.subList(half, oids.size()), timeoutMs, retries, budget, metrics);
            return;
        }
        // v1 rejects a whole PDU for one unsupported instance; keep the other values.
        if (response.getErrorStatus() == PDU.noSuchName && response.getErrorIndex() >= 1 && response.getErrorIndex() <= oids.size()) {
            int missing = response.getErrorIndex() - 1;
            SnmpOid oid = oids.get(missing);
            metrics.put(oid.name(), SnmpValues.binding(new VariableBinding(new OID(oid.oid()), Null.noSuchInstance)));
            List<SnmpOid> rest = new ArrayList<>(oids);
            rest.remove(missing);
            readBatch(target, rest, timeoutMs, retries, budget, metrics);
            return;
        }
        if (response.getErrorStatus() != PDU.noError) throw new IOException(response.getErrorStatusText());
        Map<OID, VariableBinding> bindings = new LinkedHashMap<>();
        for (VariableBinding binding : response.getVariableBindings()) bindings.put(binding.getOid(), binding);
        for (SnmpOid oid : oids) {
            VariableBinding binding = bindings.get(new OID(oid.oid()));
            if (binding == null) throw new IOException("Missing SNMP response OID: " + oid.oid());
            metrics.put(oid.name(), SnmpValues.binding(binding));
        }
    }

    private static List<SnmpOid> uniqueNames(List<SnmpOid> oids) {
        var names = new HashSet<String>();
        var reserved = new HashSet<>(oids.stream().map(SnmpOid::name).toList());
        List<SnmpOid> result = new ArrayList<>();
        for (SnmpOid oid : oids) {
            String name = oid.name();
            for (int suffix = 2; names.contains(name); suffix++) {
                name = oid.name() + "_" + suffix;
                while (reserved.contains(name)) name += "_discovered";
            }
            names.add(name);
            result.add(new SnmpOid(name, oid.oid()));
        }
        return result;
    }
    private static PDU pdu(SnmpTarget target, int type) {
        PDU pdu = target.isVersion3() ? new ScopedPDU() : new PDU();
        pdu.setType(type);
        return pdu;
    }
    private PDU exchange(SnmpTarget target, PDU pdu, int timeoutMs, int retries, Budget budget) throws IOException {
        checkOpen();
        Target<UdpAddress> destination;
        if (target.isVersion3()) {
            UserTarget<UdpAddress> user = new UserTarget<>();
            user.setSecurityName(new OctetString(target.securityName()));
            user.setSecurityLevel(SnmpSecurity.level(target.securityLevel()));
            user.setSecurityModel(org.snmp4j.security.SecurityModel.SECURITY_MODEL_USM);
            destination = user;
        } else {
            CommunityTarget<UdpAddress> community = new CommunityTarget<>();
            community.setCommunity(new OctetString(target.community()));
            destination = community;
        }
        destination.setVersion(SnmpSecurity.version(target.version()));
        destination.setAddress(new UdpAddress(target.host() + "/" + target.port()));
        int actualRetries = budget == null ? retries : Math.min(retries, 5);
        destination.setTimeout(budget == null ? timeoutMs : Math.min(timeoutMs, budget.requestTimeout(actualRetries)));
        destination.setRetries(actualRetries);
        ResponseEvent<UdpAddress> response = sessions.get(target).snmp.send(pdu, destination);
        checkOpen();
        PDU received = response == null ? null : response.getResponse();
        if (received == null) throw new NoResponseException("No SNMP response from " + target.host());
        if (received.getType() != PDU.RESPONSE) throw new IOException("Unexpected SNMP response PDU: " + PDU.getTypeString(received.getType()));
        return received;
    }
    private void checkOpen() throws InterruptedIOException {
        if (closed.get() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("SNMP collection stopped");
    }
    private static final class NoResponseException extends IOException {
        NoResponseException(String message) { super(message); }
    }
    private static final class Budget {
        final long deadline;
        final int maxRequests;
        int requests;
        Budget(int timeoutMs, int maxRequests) {
            deadline = System.nanoTime() + timeoutMs * 1_000_000L;
            this.maxRequests = maxRequests;
        }
        boolean exhausted() { return requests >= maxRequests || System.nanoTime() >= deadline; }
        long requestTimeout(int retries) throws IOException {
            if (exhausted()) throw new IOException("SNMP discovery/poll time or request limit reached");
            requests++;
            return Math.max(1, (deadline - System.nanoTime()) / 1_000_000 / (retries + 1));
        }
    }
    @Override public void close() throws IOException {
        closed.set(true);
        IOException error = null;
        for (SnmpSession session : sessions.values()) {
            try { session.close(); } catch (IOException e) { error = e; }
        }
        if (error != null) throw error;
    }
}
