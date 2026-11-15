package org.keinus.logparser.domain.parse.model;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.keinus.logparser.domain.model.LogEvent;

/** ASUS/BusyBox syslog may omit the RFC3164 hostname and use multi-word tags. */
final class AsuswrtSyslogDecoder {
    private static final Pattern HEADER = Pattern.compile(
            "^(?:<(\\d{1,3})>)?([A-Z][a-z]{2}\\s+\\d{1,2}\\s+\\d{2}:\\d{2}:\\d{2})\\s+([\\s\\S]*)$");
    private final String hostname;

    AsuswrtSyslogDecoder(String hostname) { this.hostname = hostname; }

    boolean parse(LogEvent event) {
        String raw = event.getOriginalText();
        if (raw == null || raw.isBlank()) return false;
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("protocol", "syslog");
        fields.put("syslog_sender", event.getSourceHost().replaceFirst("^/", ""));
        fields.put("syslog_received_at", event.getTimestamp().toString());
        fields.put("syslog_raw", raw);
        fields.put("syslog_SEVERITY_TEXT", "INFO");
        fields.put("syslog_MESSAGE", raw);
        fields.put("syslog_DECODE_ERRORS", "true");
        var header = HEADER.matcher(raw.stripTrailing());
        if (header.matches()) {
            int priority = header.group(1) == null ? 14 : Integer.parseInt(header.group(1));
            if (priority <= 191) {
                fields.put("syslog_FACILITY", priority >> 3);
                fields.put("syslog_SEVERITY", priority & 7);
                fields.put("syslog_SEVERITY_TEXT", new String[]{
                        "EMERG", "ALERT", "CRIT", "ERR", "WARNING", "NOTICE", "INFO", "DEBUG"}[priority & 7]);
                fields.put("syslog_TIMESTAMP", header.group(2));
                String body = header.group(3);
                // Strip only a configured hostname or the transport sender, never guess from spaces.
                for (String host : new String[]{hostname, (String) fields.get("syslog_sender")}) {
                    if (host != null && !host.isBlank() && body.startsWith(host + " ")) {
                        fields.put("syslog_HOST", host);
                        body = body.substring(host.length() + 1);
                        break;
                    }
                }
                int colon = body.indexOf(": ");
                if (colon >= 0) {
                    fields.put("syslog_TAG", body.substring(0, colon));
                    body = body.substring(colon + 2);
                }
                fields.put("syslog_MESSAGE", body);
                fields.put("syslog_DECODE_ERRORS", "false");
            }
        }
        // Key/value text stays inside the message; it cannot override transport identity.
        event.setFields(fields);
        return true;
    }
}
