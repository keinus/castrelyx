package org.castrelyx.manager.hunt.v2;

import java.util.*;
import java.util.stream.Collectors;

/** Explicit extraction of native protocol and Windows event fields, without exposing envelopes. */
final class PriorityHuntObservationFields {
  private PriorityHuntObservationFields() {}

  static String projection(boolean physical, Set<String> indicatorTypes, boolean activity) {
    var fields = new LinkedHashMap<String, String>();
    fields.put("src_ip", textField(physical, "src_ip", "SourceIp", "IpAddress"));
    fields.put("dst_ip", textField(physical, "dst_ip", "DestinationIp"));
    if (indicatorTypes.isEmpty() || indicatorTypes.contains("ip")) {
      fields.put("src_port", numericField(physical, "src_port", "SourcePort", "UInt16"));
      fields.put("dst_port", numericField(physical, "dst_port", "DestinationPort", "UInt16"));
      fields.put("protocol", "lower(" + textField(physical, "protocol", "Protocol") + ")");
      fields.put("connection_state", field(physical, "connection_state"));
      fields.put("bytes_sent", numericField(physical, "bytes_sent", "orig_ip_bytes", "UInt64"));
      fields.put("bytes_received", numericField(physical, "bytes_received", "resp_ip_bytes", "UInt64"));
      fields.put("local_orig", booleanField(extra("local_orig")));
      fields.put("local_resp", booleanField(extra("local_resp")));
    }
    // A Suricata flow_id and a Zeek uid are different namespaces. Do not use either across sensors.
    fields.put("connection_uid", "coalesce(nullIf(" + field(physical, "connection_uid") + ",''),"
        + extra("connection_uid") + "," + paths("raw.data.conn.uid") + ",'')");
    fields.put("process_name", field(physical, "process_name"));
    fields.put("process_id", field(physical, "process_id"));
    if (activity || indicatorTypes.contains("ip")) {
      fields.put("outcome",field(physical,"outcome"));
      fields.put("initiated", booleanField(extra("Initiated","initiated")));
    }
    if (activity || !indicatorTypes.isEmpty()) fields.put("process_guid",field(physical,"process_guid"));
    if (indicatorTypes.contains("domain"))
      for (String key : List.of("dns_query","tls_server_name","http_host")) fields.put(key,domain(key));
    if (indicatorTypes.contains("sha256")) fields.put("observed_sha256",sha256());
    if (!indicatorTypes.isEmpty()) fields.put("community_id",field(physical,"community_id"));
    if (activity) {
      String code = field(physical,"event_code");
      fields.put("event_code",code);
      fields.put("native_event_id","coalesce(" + extra("record_id","audit_id","dedup_key") + ",'')");
      fields.put("actor", accountActor(physical,code));
      fields.put("realm", role(code,extra("TargetDomainName"),extra("SubjectDomainName"),field(physical,"realm")));
      // The collector historically copied SubjectLogonId into session_id for some failed logons.
      // Keep Windows target/subject LUIDs and Sysmon LogonGuid strictly separate.
      fields.put("session_id",session(physical,code));
      fields.put("provider",field(physical,"provider"));
      fields.put("channel",field(physical,"channel"));
      fields.put("auth_target_sid","ifNull(" + extra("TargetUserSid") + ",'')");
      fields.put("member_sid","ifNull(" + extra("MemberSid") + ",'')");
      fields.put("group_sid","ifNull(" + extra("TargetSid") + ",'')");
      fields.put("audit_success",booleanField(extra("audit_success")));
      String sudo = sudoAccounts(physical);
      fields.put("sudo_caller", "arrayElement(" + sudo + ",1)");
      fields.put("sudo_run_as", "arrayElement(" + sudo + ",2)");
    }
    return fields.entrySet().stream().map(e -> e.getValue() + " AS " + e.getKey()).collect(Collectors.joining(",\n"));
  }

  private static String accountActor(boolean physical, String code) {
    return role(code,extra("TargetUserName"),extra("SubjectUserName"),
        "coalesce(" + extra("User") + ",nullIf(" + field(physical,"actor") + ",''),'')");
  }

  private static String session(boolean physical,String code) {
    return role(code,extra("TargetLogonId"),extra("SubjectLogonId"),
        "if(raw.event_type IN ('process.start','process.network')," + processSession() + ","
            + field(physical,"session_id") + ")");
  }

  private static String processSession() {
    return "coalesce(" + extra("LogonId") + ",nullIf(" + extra("session_id") + ",ifNull(" + extra("LogonGuid") + ",'')),'')";
  }

  static String identifiableLogin(boolean physical) {
    String actor = accountActor(physical,field(physical,"event_code"));
    return "raw.asset_uid!='' AND lower(trimBoth(" + actor + ")) NOT IN "
        + "('','-','?','unknown','none','null','anonymous','anonymous logon','system','shared')";
  }

  static String linkedLogin(boolean physical) {
    String code = field(physical,"event_code");
    String provider = "lower(" + field(physical,"provider") + ")", channel = "lower(" + field(physical,"channel") + ")";
    String trustedAudit = "((" + provider + "='microsoft-windows-security-auditing' AND " + channel + " IN ('','security'))"
        + " OR (" + provider + "='' AND " + channel + "='security'))";
    return identifiableLogin(physical) + " AND lower(" + field(physical,"outcome") + ") IN ('','success')"
        + " AND lower(ifNull(" + extra("audit_success") + ",'')) NOT IN ('0','false','failure')"
        + " AND (" + code + "='' OR (" + code + "='4624' AND " + trustedAudit + "))"
        + " AND " + joinIdentifier(physical,session(physical,code),code+"='4624'");
  }

  private static String joinIdentifier(boolean physical,String value,String windowsAudit) {
    String session = "lower(" + value + ")";
    String guid = "lower(replaceAll(replaceAll(" + field(physical,"process_guid") + ",'{',''),'}',''))";
    String luid = "(match(" + session + ",'^0x[0-9a-f]{1,16}$') OR accurateCastOrNull(" + session + ",'UInt64')>0)";
    return "((" + session + " NOT IN ('','0','-','?','unknown','null','unset','4294967295',"
        + "'00000000-0000-0000-0000-000000000000','{00000000-0000-0000-0000-000000000000}')"
        + " AND NOT match(" + session + ",'^(0x)?0+$') AND (NOT (" + windowsAudit + ") AND NOT startsWith("
        + session + ",'0x') OR " + luid + ")) OR (match(" + guid + ",'^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$')"
        + " AND " + guid + "!='00000000-0000-0000-0000-000000000000'))";
  }

  static String linkedSocket(boolean physical) {
    return "raw.asset_uid!='' AND toIPv6OrNull(" + textField(physical,"src_ip","SourceIp","IpAddress") + ") IS NOT NULL"
        + " AND toIPv6OrNull(" + textField(physical,"dst_ip","DestinationIp") + ") IS NOT NULL"
        + " AND " + numericField(physical,"src_port","SourcePort","UInt16") + ">0"
        + " AND " + numericField(physical,"dst_port","DestinationPort","UInt16") + ">0"
        + " AND lower(" + textField(physical,"protocol","Protocol") + ") IN ('tcp','udp')"
        + " AND " + joinIdentifier(physical,processSession(),"0");
  }

  private static String sudoAccounts(boolean physical) {
    String caller = "ifNull(" + extra("sudo_caller") + ",'')";
    String runAs = "ifNull(" + extra("sudo_run_as") + ",'')";
    String account = "[a-zA-Z0-9_.@-]{1,128}";
    String pattern = "^[ ]*(" + account + ")[ ]*:[ ]*TTY=[^;[:cntrl:]]{1,128};"
        + "[ ]*PWD=[^;[:cntrl:]]+;[ ]*USER=(" + account + ")[ ]*;[ ]*COMMAND=";
    // Match the native sudo header only. USER= in the executed command cannot supply the target.
    return "if(raw.event_type='auth.privilege.sudo' AND " + extra("program") + "='sudo',if(match("
        + caller + ",'^" + account + "$') AND match(" + runAs + ",'^" + account + "$'),["
        + caller + "," + runAs + "],extractGroups(" + field(physical,"message") + ",'" + pattern + "')),[])";
  }

  private static String role(String code, String target, String subject, String otherwise) {
    return "multiIf(" + code + " IN ('4624','4625'),ifNull(" + target + ",''),"
        + code + " IN ('4672','4728','4732','4756'),ifNull(" + subject + ",'')," + otherwise + ")";
  }

  static String domain(String key) {
    String types;
    String value;
    switch (key) {
      case "dns_query" -> {
        types = "'zeek.dns','suricata.dns','process.dns'";
        value = "coalesce(" + extra("query","QueryName") + "," + paths("data.dns.queries[0].rrname",
            "data.dns.rrname","raw.data.dns.queries[0].rrname","raw.data.dns.rrname") + ",'')";
      }
      case "tls_server_name" -> {
        types = "'zeek.ssl','suricata.tls'";
        value = "coalesce(" + extra("server_name","serverName") + "," + paths("data.tls.sni","raw.data.tls.sni") + ",'')";
      }
      case "http_host" -> {
        types = "'zeek.http','suricata.http'";
        String host = "coalesce(" + extra("http_host") + ",if(raw.event_type='zeek.http',"
            + extra("host") + "," + paths("data.http.hostname","raw.data.http.hostname") + "),'')";
        String port = "toUInt32OrZero(extract(" + host + ",':([0-9]{1,5})$'))";
        value = "if(" + port + " BETWEEN 1 AND 65535,replaceRegexpOne(" + host + ",':[0-9]{1,5}$','')," + host + ")";
      }
      default -> throw new IllegalArgumentException();
    }
    return "if(raw.event_type IN (" + types + "),replaceRegexpOne(lower(tryIdnaEncode(lowerUTF8("
        + value + "))), '[.]$',''), '')";
  }

  static String sha256() {
    // A generic digest or a SHA1 value does not establish the SHA-256 algorithm.
    String labeled = "extract(ifNull(" + extra("Hashes") + ",''),'(?i)(?:^|[,;])[ ]*SHA256=([0-9a-f]{64})(?:[ ]*[,;]|$)')";
    String digest = "lower(coalesce(" + extra("sha256") + "," + paths("data.fileinfo.sha256","raw.data.fileinfo.sha256")
        + "," + labeled + "))";
    return "if(raw.event_type IN ('process.start','file.hash','suricata.fileinfo','zeek.files') AND match("
        + digest + ",'^[0-9a-f]{64}$')," + digest + ",'')";
  }

  private static String field(boolean physical,String name) {
    return physical ? "raw." + HuntReadModel.PREFIX + name : HuntFields.require(name).expression();
  }
  private static String textField(boolean physical, String name, String... fallbackKeys) {
    return "coalesce(nullIf(" + field(physical,name) + ",'')," + extra(fallbackKeys) + ",'')";
  }
  private static String numericField(boolean physical,String name,String fallbackKey,String type) {
    return "coalesce(accurateCastOrNull(" + field(physical,name) + ",'" + type + "'),accurateCastOrNull("
        + extra(fallbackKey) + ",'" + type + "'))";
  }
  private static String booleanField(String expression) {
    return "transform(lower(ifNull(" + expression + ",'')),['true','1','false','0'],"
        + "[true,true,false,false],CAST(NULL AS Nullable(Bool)))";
  }
  private static String paths(String... paths) {
    return "coalesce(" + Arrays.stream(paths).map(p -> "nullIf(JSON_VALUE(raw.event_json,'$." + p + "'),'')")
        .collect(Collectors.joining(",")) + ")";
  }
  private static String extra(String... keys) {
    var expressions = new ArrayList<String>();
    for (String prefix : List.of("", "data.", "fields.", "raw.data.", "payload."))
      for (String key : keys) expressions.add(prefix + "\"" + key + "\"");
    return paths(expressions.toArray(String[]::new));
  }
}
