package org.keinus.logparser.domain.input.model.snmp;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Set;

/** Bounded, read-only discovery. An existing explicit OID list keeps its GET-only behavior. */
record SnmpDiscoveryConfig(boolean enabled, String profile, long rediscoveryIntervalMs,
                           int maxRepetitions, int maxDiscoveredOids, int timeoutMs, int maxRequests) {
    static SnmpDiscoveryConfig from(JsonNode root) {
        String fallback = root.path("oids").isArray() && !root.path("oids").isEmpty() ? "manual" : "auto";
        String mode = option(root, "collectionMode", fallback);
        if (!Set.of("auto", "manual").contains(mode))
            throw new IllegalArgumentException("SNMP collectionMode must be auto or manual");
        String profile = option(root, "profile", "standard");
        if (!Set.of("standard", "network", "system").contains(profile))
            throw new IllegalArgumentException("SNMP profile must be standard, network or system");
        return new SnmpDiscoveryConfig(mode.equals("auto"), profile,
                integer(root, "rediscoveryIntervalMs", 900_000, 1000, 86_400_000),
                (int) integer(root, "maxRepetitions", 25, 1, 100),
                (int) integer(root, "maxDiscoveredOids", 4096, 1, 16384),
                (int) integer(root, "discoveryTimeoutMs", 30000, 100, 300000),
                (int) integer(root, "maxWalkRequests", 256, 1, 4096));
    }

    private static String option(JsonNode root, String key, String fallback) {
        JsonNode value = root.get(key);
        if (value == null) return fallback;
        if (!value.isTextual()) throw new IllegalArgumentException("SNMP " + key + " must be a string");
        return value.textValue();
    }

    private static long integer(JsonNode root, String key, long fallback, long min, long max) {
        JsonNode value = root.get(key);
        if (value == null) return fallback;
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < min || value.longValue() > max)
            throw new IllegalArgumentException("SNMP " + key + " must be an integer in " + min + ".." + max);
        return value.longValue();
    }
}
