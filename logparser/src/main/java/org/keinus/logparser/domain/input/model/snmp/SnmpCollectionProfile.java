package org.keinus.logparser.domain.input.model.snmp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.snmp4j.smi.OID;

/** Numeric definitions are bundled; no MIB files or vendor tree scan is required. */
final class SnmpCollectionProfile {
    record ObjectDefinition(String name, String oid, boolean scalar) {
        String metricName(OID instance) {
            String suffix = instance.toDottedString().substring(oid.length() + 1);
            if (scalar) return suffix.equals("0") ? name : null;
            return suffix.matches("[0-9]+") ? name + "_" + suffix : null;
        }
    }
    record Subtree(String oid, List<ObjectDefinition> objects) {
        String metricName(OID instance) {
            for (ObjectDefinition object : objects) {
                if (instance.startsWith(new OID(object.oid())) && instance.size() > new OID(object.oid()).size())
                    return object.metricName(instance);
            }
            return null;
        }
    }

    static List<Subtree> subtrees(String profile) {
        List<Subtree> trees = new ArrayList<>();
        trees.add(tree("1.3.6.1.2.1.1", true,
                "1:sysDescr", "2:sysObjectID", "3:sysUpTime", "4:sysContact", "5:sysName", "6:sysLocation", "7:sysServices"));
        if (!profile.equals("system")) {
            trees.add(tree("1.3.6.1.2.1.2.2.1", false,
                    "1:ifIndex", "2:ifDescr", "3:ifType", "4:ifMtu", "5:ifSpeed", "6:ifPhysAddress",
                    "7:ifAdminStatus", "8:ifOperStatus", "9:ifLastChange", "10:ifInOctets", "11:ifInUcastPkts",
                    "13:ifInDiscards", "14:ifInErrors", "16:ifOutOctets", "17:ifOutUcastPkts", "19:ifOutDiscards", "20:ifOutErrors"));
            trees.add(tree("1.3.6.1.2.1.31.1.1.1", false,
                    "1:ifName", "6:ifHCInOctets", "7:ifHCInUcastPkts", "10:ifHCOutOctets", "11:ifHCOutUcastPkts",
                    "15:ifHighSpeed", "18:ifAlias", "19:ifCounterDiscontinuityTime"));
        }
        if (profile.equals("standard")) {
            trees.add(tree("1.3.6.1.2.1.25.1", true, "1:hrSystemUptime", "5:hrSystemNumUsers", "6:hrSystemProcesses", "7:hrSystemMaxProcesses"));
            trees.add(tree("1.3.6.1.2.1.25.2", true, "2:hrMemorySize"));
            trees.add(tree("1.3.6.1.2.1.25.2.3.1", false,
                    "1:hrStorageIndex", "2:hrStorageType", "3:hrStorageDescr", "4:hrStorageAllocationUnits", "5:hrStorageSize", "6:hrStorageUsed"));
            trees.add(tree("1.3.6.1.2.1.25.3.3.1", false, "2:hrProcessorLoad"));
        }
        return List.copyOf(trees);
    }

    private static Subtree tree(String root, boolean scalar, String... columns) {
        List<ObjectDefinition> objects = new ArrayList<>();
        for (String column : columns) {
            String[] parts = column.split(":", 2);
            objects.add(new ObjectDefinition(parts[1], root + "." + parts[0], scalar));
        }
        // A single scalar root avoids walking unrelated HR tables twice.
        return new Subtree(root.equals("1.3.6.1.2.1.25.2") ? root + ".2" : root, List.copyOf(objects));
    }

    static List<Map<String, Object>> interfaces(Map<String, Object> metrics) {
        Map<String, Map<String, Object>> interfaces = new LinkedHashMap<>();
        Map<String, String> columns = Map.of("1.3.6.1.2.1.2.2.1.1.", "if_index_value",
                "1.3.6.1.2.1.2.2.1.2.", "description", "1.3.6.1.2.1.31.1.1.1.1.", "name",
                "1.3.6.1.2.1.31.1.1.1.18.", "alias");
        for (Object metric : metrics.values()) {
            if (!(metric instanceof Map<?, ?> binding) || !"success".equals(binding.get("status"))) continue;
            String oid = String.valueOf(binding.get("oid"));
            for (var column : columns.entrySet()) {
                if (!oid.startsWith(column.getKey())) continue;
                String index = oid.substring(column.getKey().length());
                if (!index.matches("[0-9]+")) continue;
                Map<String, Object> item = interfaces.computeIfAbsent(index, key -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("if_index", key);
                    return row;
                });
                if (!column.getValue().equals("if_index_value")) item.put(column.getValue(), binding.get("value"));
            }
        }
        interfaces.values().forEach(row -> row.putIfAbsent("name", row.getOrDefault("description", "ifIndex:" + row.get("if_index"))));
        return List.copyOf(interfaces.values());
    }
}
