package org.castrelyx.manager.asset;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;
import java.util.TreeSet;
import org.apache.hc.core5.net.InetAddressUtils;
import org.springframework.jdbc.core.JdbcTemplate;

/** Persists intervals inside the authenticated source's ownership transaction. */
public final class AgentAssetHistory {
  private static final Duration ADDRESS_FRESHNESS = Duration.ofHours(26);
  private static final Duration RETENTION = Duration.ofDays(30);
  private final JdbcTemplate db;

  AgentAssetHistory(JdbcTemplate db) {
    this.db = db;
  }

  void closeBinding(String source, Instant at) {
    db.update("""
        update hunt_agent_binding_history
        set until_at = greatest(bound_at, ?)
        where source_id = ? and until_at is null
        """, Timestamp.from(at), source);
  }

  // The authenticated observation row already serializes changes for this source.
  void openConflict(String source, Instant at) {
    db.update("""
        insert into hunt_agent_binding_conflicts(source_id,conflict_from)
        select ?,? where not exists (
          select 1 from hunt_agent_binding_conflicts where source_id=? and until_at is null)
        """, source, Timestamp.from(at), source);
  }

  void closeConflict(String source, Instant at) {
    db.update("""
        update hunt_agent_binding_conflicts set until_at=?
        where source_id=? and until_at is null and conflict_from<?
        """, Timestamp.from(at), source, Timestamp.from(at));
  }

  void recordBinding(String source, long asset, Instant observedAt, Timestamp confirmedAt) {
    db.update("""
        update hunt_agent_binding_history
        set until_at = greatest(bound_at, ?)
        where source_id = ? and until_at is null and (asset_id <> ? or bound_at <> ?)
        """, Timestamp.from(observedAt), source, asset, confirmedAt);
    db.update("""
        insert into hunt_agent_binding_history (source_id, asset_id, bound_at)
        values (?, ?, ?)
        on duplicate key update bound_at = bound_at
        """, source, asset, confirmedAt);
  }

  void closeAddresses(String source, Instant at) {
    Timestamp time = Timestamp.from(at);
    db.update("""
        update hunt_agent_address_history set valid_until = greatest(valid_from, ?)
        where source_id = ? and valid_until > ?
        """, time, source, time);
  }

  void recordAddress(String source, long asset, String ip, Instant at) {
    recordAddresses(source, asset, "identity", ip == null ? Set.of() : Set.of(ip), at);
  }

  private void recordAddresses(String source, long asset, String scope, Set<String> addresses, Instant at) {
    Timestamp time = Timestamp.from(at);
    Timestamp expires = Timestamp.from(at.plus(ADDRESS_FRESHNESS));
    var active = db.query("""
        select asset_id, ip_address, valid_from from hunt_agent_address_history
        where source_id = ? and address_scope = ? and valid_from <= ? and valid_until > ?
        """, (rs, n) -> new AddressInterval(rs.getLong(1), rs.getString(2), rs.getTimestamp(3)),
        source, scope, time, time);
    var additions = new TreeSet<>(addresses);
    for (var interval : active) {
      boolean kept = interval.asset() == asset && additions.remove(interval.ip());
      db.update("""
          update hunt_agent_address_history set valid_until = ?
          where source_id = ? and address_scope = ? and ip_address = ? and valid_from = ?
          """, kept ? expires : time, source, scope, interval.ip(), interval.begin());
    }
    for (String ip : additions) {
      db.update("""
          insert into hunt_agent_address_history
            (source_id, asset_id, address_scope, ip_address, valid_from, valid_until)
          values (?, ?, ?, ?, ?, ?)
          """, source, asset, scope, ip, time, expires);
    }
  }

  void recordInterface(String source, long asset, String adapter, Instant at, Set<String> addresses,
      boolean conflictingSnapshot) {
    String scope = digest(adapter);
    String snapshot = digest(String.join(",", new TreeSet<>(addresses)));
    var prior = db.query("""
        select asset_id, observed_at, snapshot_digest, conflicted from hunt_agent_interface_observations
        where source_id = ? and address_scope = ?
        """, (row, n) -> new InterfaceObservation(row.getLong(1), row.getTimestamp(2).toInstant(),
        row.getString(3), row.getBoolean(4)), source, scope);
    boolean conflict = conflictingSnapshot;
    if (!prior.isEmpty() && prior.getFirst().asset() == asset) {
      var previous = prior.getFirst();
      if (at.isBefore(previous.at())) return;
      if (at.equals(previous.at())) {
        conflict |= previous.conflicted() || !snapshot.equals(previous.snapshot());
        if (conflict == previous.conflicted()) return;
      }
    }
    db.update("""
        insert into hunt_agent_interface_observations
          (source_id, address_scope, asset_id, observed_at, snapshot_digest, conflicted)
        values (?, ?, ?, ?, ?, ?)
        on duplicate key update asset_id=values(asset_id), observed_at=values(observed_at),
          snapshot_digest=values(snapshot_digest), conflicted=values(conflicted)
        """, source, scope, asset, Timestamp.from(at), snapshot, conflict);
    recordAddresses(source, asset, scope, conflict ? Set.of() : addresses, at);
  }

  void prune() {
    Timestamp before = Timestamp.from(Instant.now().minus(RETENTION));
    db.update("delete from hunt_agent_address_history where valid_until < ?", before);
    db.update("delete from hunt_agent_binding_history where until_at < ?", before);
    db.update("delete from hunt_agent_binding_conflicts where until_at < ?", before);
    db.update("delete from hunt_agent_interface_observations where observed_at < ?", before);
  }

  private static String digest(String value) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private record AddressInterval(long asset, String ip, Timestamp begin) {}
  private record InterfaceObservation(long asset, Instant at, String snapshot, boolean conflicted) {}

  /** Normalizes only literal unicast endpoint addresses. */
  public static String canonicalAddress(String value) {
    if (value == null || value.length() > 45 || value.indexOf('%') >= 0
        || !(InetAddressUtils.isIPv4(value) || InetAddressUtils.isIPv6(value)
            || InetAddressUtils.isIPv4MappedIPv6(value))) return null;
    try {
      var ip = InetAddress.getByName(value);
      byte[] octets = ip.getAddress();
      if (ip.isAnyLocalAddress() || ip.isLoopbackAddress() || ip.isLinkLocalAddress() || ip.isMulticastAddress()
          || octets.length == 4 && ((octets[0] & 255) == 0 || (octets[0] & 255) >= 224)) return null;
      return ip.getHostAddress();
    } catch (UnknownHostException e) {
      return null;
    }
  }
}
