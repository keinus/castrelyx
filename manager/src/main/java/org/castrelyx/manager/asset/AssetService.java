package org.castrelyx.manager.asset;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AssetService {
  private static final String TRANSFORMED_AGENT = "transformed-agent";
  private static final Duration MAX_OBSERVATION_CLOCK_LEAD = Duration.ofMinutes(5);
  private final JdbcTemplate jdbcTemplate;
  private final AgentAssetHistory agentHistory;

  public AssetService(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
    this.agentHistory = new AgentAssetHistory(jdbcTemplate);
  }

  public List<Asset> listAssets() {
    return jdbcTemplate.query("""
        select id, asset_uid, name, asset_type, management_ip, location, description, status, first_seen_at, last_seen_at
        from assets
        order by id desc
        """, AssetService::asset);
  }

  /** Resolve only unambiguous registered management addresses; never guess across conflicts. */
  public java.util.Map<String, String> telemetryAliases() {
    List<Asset> assets = listAssets();
    var byAddress = assets.stream()
        .filter(asset -> asset.managementIp() != null && !asset.managementIp().isBlank())
        .collect(java.util.stream.Collectors.groupingBy(asset -> asset.managementIp().trim()));
    java.util.Map<String, String> aliases = new java.util.TreeMap<>();
    byAddress.forEach((address, matches) -> {
      if (matches.size() == 1) {
        String uid = matches.getFirst().assetUid();
        if (!address.equals(uid) && assets.stream().noneMatch(asset -> address.equals(asset.assetUid())))
          aliases.put(address, uid);
      }
    });
    return java.util.Map.copyOf(aliases);
  }

  public Asset createManualAsset(AssetCreateRequest request) {
    AssetType type = request.assetType() == null ? AssetType.UNKNOWN : request.assetType();
    String assetUid = "manual-" + UUID.randomUUID();
    Instant now = Instant.now();
    KeyHolder keyHolder = new GeneratedKeyHolder();
    jdbcTemplate.update(connection -> {
      var ps = connection.prepareStatement("""
          insert into assets(asset_uid, name, asset_type, management_ip, location, description, status, first_seen_at, last_seen_at, created_at, updated_at)
          values (?, ?, ?, ?, ?, ?, 'active', ?, ?, ?, ?)
          """, new String[] {"id"});
      ps.setString(1, assetUid);
      ps.setString(2, normalizeRequired(request.name()));
      ps.setString(3, type.name());
      ps.setString(4, normalizeOptional(request.managementIp()));
      ps.setString(5, normalizeOptional(request.location()));
      ps.setString(6, normalizeOptional(request.description()));
      ps.setTimestamp(7, Timestamp.from(now));
      ps.setTimestamp(8, Timestamp.from(now));
      ps.setTimestamp(9, Timestamp.from(now));
      ps.setTimestamp(10, Timestamp.from(now));
      return ps;
    }, keyHolder);
    return getAsset(keyHolder.getKey().longValue());
  }

  public Asset getAsset(long id) {
    return jdbcTemplate.queryForObject("""
        select id, asset_uid, name, asset_type, management_ip, location, description, status, first_seen_at, last_seen_at
        from assets
        where id = ?
        """, AssetService::asset, id);
  }

  public Asset updateEditableFields(long id, AssetUpdateRequest request) {
    Instant now = Instant.now();
    jdbcTemplate.update("""
        update assets
        set name = ?, location = ?, description = ?, updated_at = ?
        where id = ?
        """,
        normalizeRequired(request.name()),
        normalizeOptional(request.location()),
        normalizeOptional(request.description()),
        Timestamp.from(now),
        id);
    return getAsset(id);
  }

  public void deleteAsset(long id) {
    jdbcTemplate.update("update alert_instances set asset_id = null where asset_id = ?", id);
    jdbcTemplate.update("delete from asset_merge_candidates where primary_asset_id = ? or candidate_asset_id = ?", id, id);
    jdbcTemplate.update("delete from asset_source_bindings where asset_id = ?", id);
    jdbcTemplate.update("delete from assets where id = ?", id);
  }

  public Asset upsertObservedAsset(String assetUid, String name, AssetType type, String managementIp) {
    var existing = jdbcTemplate.query("select id from assets where asset_uid = ?", (rs, rowNum) -> rs.getLong("id"), assetUid);
    Instant now = Instant.now();
    if (existing.isEmpty()) {
      KeyHolder keyHolder = new GeneratedKeyHolder();
      jdbcTemplate.update(connection -> {
        var ps = connection.prepareStatement("""
            insert into assets(asset_uid, name, asset_type, management_ip, status, first_seen_at, last_seen_at, created_at, updated_at)
            values (?, ?, ?, ?, 'active', ?, ?, ?, ?)
            """, new String[] {"id"});
        ps.setString(1, assetUid);
        ps.setString(2, name == null || name.isBlank() ? assetUid : name);
        ps.setString(3, type == null ? AssetType.UNKNOWN.name() : type.name());
        ps.setString(4, managementIp);
        ps.setTimestamp(5, Timestamp.from(now));
        ps.setTimestamp(6, Timestamp.from(now));
        ps.setTimestamp(7, Timestamp.from(now));
        ps.setTimestamp(8, Timestamp.from(now));
        return ps;
      }, keyHolder);
      return getAsset(keyHolder.getKey().longValue());
    }
    jdbcTemplate.update("""
        update assets
        set name = coalesce(?, name), asset_type = ?, management_ip = coalesce(?, management_ip), last_seen_at = ?, updated_at = ?
        where id = ?
        """,
        name,
        type == null ? AssetType.UNKNOWN.name() : type.name(),
        managementIp,
        Timestamp.from(now),
        Timestamp.from(now),
        existing.getFirst());
    return getAsset(existing.getFirst());
  }

  public AssetSourceBinding bindSource(long assetId, SourceType sourceType, String sourceId, String sourceKey, int confidence) {
    return bindSource(assetId, sourceType, sourceId, sourceKey, confidence, null);
  }

  private AssetSourceBinding bindSource(long assetId, SourceType sourceType, String sourceId,
      String sourceKey, int confidence, Timestamp at) {
    Instant now = Instant.now();
    KeyHolder keyHolder = new GeneratedKeyHolder();
    jdbcTemplate.update(connection -> {
      var ps = connection.prepareStatement("""
          insert into asset_source_bindings(
            asset_id, source_type, source_id, source_key, confidence, last_seen_at, created_at, attributed_since)
          values (?, ?, ?, ?, ?, ?, ?, greatest(current_timestamp(3), coalesce(?, current_timestamp(3))))
          """, new String[] {"id"});
      ps.setLong(1, assetId);
      ps.setString(2, sourceType.name());
      ps.setString(3, sourceId);
      ps.setString(4, sourceKey);
      ps.setInt(5, confidence);
      ps.setTimestamp(6, Timestamp.from(now));
      ps.setTimestamp(7, Timestamp.from(now));
      ps.setTimestamp(8, at);
      return ps;
    }, keyHolder);
    return source(keyHolder.getKey().longValue());
  }

  @Transactional
  public boolean observeAgentBinding(String sourceId, Instant observedAt, String assetUid, String name,
      AssetType type, String managementIp, boolean conflictingObservation, boolean conflictingAddress) {
    Instant at = observedAt.truncatedTo(ChronoUnit.MILLIS);
    if (!validObservationTime(at)) return false;
    Timestamp storedAt = Timestamp.from(at);
    String address = AgentAssetHistory.canonicalAddress(managementIp);
    jdbcTemplate.update("""
        insert into agent_binding_observations
          (source_id, observed_at, asset_uid, conflicted, management_ip, address_conflicted)
        values (?, ?, ?, ?, ?, ?)
        on duplicate key update source_id = source_id
        """, sourceId, storedAt, conflictingObservation ? null : assetUid, conflictingObservation,
        conflictingObservation || conflictingAddress ? null : address, conflictingObservation || conflictingAddress);
    var previous = jdbcTemplate.queryForObject("""
        select observed_at, asset_uid, conflicted, management_ip, address_conflicted
        from agent_binding_observations where source_id = ? for update
        """, (rs, n) -> new AgentBindingObservation(
        rs.getTimestamp("observed_at").toInstant(), rs.getString("asset_uid"), rs.getBoolean("conflicted"),
        rs.getString("management_ip"), rs.getBoolean("address_conflicted")), sourceId);
    if (at.isBefore(previous.at())) return false;
    boolean sameTime = at.equals(previous.at());
    boolean conflict = conflictingObservation
        || sameTime && (previous.conflicted() || !Objects.equals(assetUid, previous.assetUid()));
    boolean addressConflict = conflict || conflictingAddress
        || sameTime && (previous.addressConflicted() || !Objects.equals(address, previous.address()));
    jdbcTemplate.update("""
        update agent_binding_observations
        set observed_at = ?, asset_uid = ?, conflicted = ?, management_ip = ?, address_conflicted = ?
        where source_id = ?
        """, storedAt, conflict ? null : assetUid, conflict, addressConflict ? null : address,
        addressConflict, sourceId);
    if (conflict) {
      agentHistory.openConflict(sourceId, at);
      agentHistory.closeBinding(sourceId, at);
      agentHistory.closeAddresses(sourceId, at);
      return false;
    }
    if (previous.conflicted()) agentHistory.closeConflict(sourceId, at);
    if (previous.conflicted() || !Objects.equals(assetUid, previous.assetUid())) {
      agentHistory.closeAddresses(sourceId, at);
    }

    Asset asset = upsertObservedAsset(assetUid, name, type, addressConflict ? null : address);
    long bindingId = refreshSourceBinding(asset.id(), SourceType.AGENT, sourceId, TRANSFORMED_AGENT, 90,
        previous.conflicted(), storedAt);
    Timestamp confirmedAt = jdbcTemplate.queryForObject(
        "select attributed_since from asset_source_bindings where id = ?", Timestamp.class, bindingId);
    agentHistory.recordBinding(sourceId, asset.id(), at, confirmedAt);
    agentHistory.recordAddress(sourceId, asset.id(), addressConflict ? null : address, at);
    return true;
  }

  @Transactional
  public void observeAgentInterface(String sourceId, String assetUid, String adapter, Instant observedAt,
      Set<String> addresses, boolean conflictingSnapshot) {
    Instant at = observedAt.truncatedTo(ChronoUnit.MILLIS);
    if (!validObservationTime(at)) return;
    var sources = jdbcTemplate.query("""
        select asset_uid, conflicted from agent_binding_observations where source_id = ? for update
        """, (rs, n) -> new InterfaceOwner(rs.getString("asset_uid"), rs.getBoolean("conflicted")), sourceId);
    if (sources.isEmpty() || sources.getFirst().conflicted()) return;
    String owner = sources.getFirst().assetUid();
    if (!conflictingSnapshot && !assetUid.equals(owner)) return;
    var owners = jdbcTemplate.query("""
        select h.asset_id from hunt_agent_binding_history h join assets a on a.id=h.asset_id
        where h.source_id=? and h.bound_at<=? and h.until_at is null and a.asset_uid=?
        limit 2
        """, (rs, n) -> rs.getLong("asset_id"), sourceId, Timestamp.from(at), owner);
    if (owners.size() == 1) {
      agentHistory.recordInterface(sourceId, owners.getFirst(), adapter, at, addresses, conflictingSnapshot);
    }
  }

  public void pruneAgentHistory() {
    agentHistory.prune();
  }

  private static boolean validObservationTime(Instant at) {
    return !at.isBefore(Instant.EPOCH.plusSeconds(1))
        && !at.isAfter(Instant.now().plus(MAX_OBSERVATION_CLOCK_LEAD));
  }

  public void refreshSourceBinding(long assetId, SourceType sourceType, String sourceId, String sourceKey,
      int confidence) {
    refreshSourceBinding(assetId, sourceType, sourceId, sourceKey, confidence, false, null);
  }

  private long refreshSourceBinding(long assetId, SourceType sourceType, String sourceId, String sourceKey,
      int confidence, boolean restartAttribution, Timestamp at) {
    List<Long> existing = jdbcTemplate.query("""
        select id from asset_source_bindings
        where source_type = ? and source_id = ? and (source_key = ? or (source_key is null and ? is null))
        order by id
        """, (rs, n) -> rs.getLong("id"), sourceType.name(), sourceId, sourceKey, sourceKey);
    if (existing.isEmpty()) {
      return bindSource(assetId, sourceType, sourceId, sourceKey, confidence, at).id();
    }
    long id = existing.getFirst();
    // MariaDB evaluates SET left to right, so compare the previous asset_id first.
    jdbcTemplate.update("""
        update asset_source_bindings
        set attributed_since = case when asset_id <> ? or ?
              then greatest(current_timestamp(3), coalesce(?, current_timestamp(3))) else attributed_since end,
            asset_id = ?, confidence = ?, last_seen_at = ?
        where id = ?
        """, assetId, restartAttribution, at, assetId, confidence, Timestamp.from(Instant.now()), id);
    return id;
  }

  private record AgentBindingObservation(Instant at, String assetUid, boolean conflicted,
                                         String address, boolean addressConflicted) {}
  private record InterfaceOwner(String assetUid, boolean conflicted) {}

  public List<AssetSourceBinding> sources(long assetId) {
    return jdbcTemplate.query("""
        select id, asset_id, source_type, source_id, source_key, confidence, last_seen_at
        from asset_source_bindings
        where asset_id = ?
        order by id
        """, AssetService::source, assetId);
  }

  public MergeCandidate createMergeCandidate(long primaryAssetId, long candidateAssetId, String reason, int confidence) {
    KeyHolder keyHolder = new GeneratedKeyHolder();
    jdbcTemplate.update(connection -> {
      var ps = connection.prepareStatement("""
          insert into asset_merge_candidates(primary_asset_id, candidate_asset_id, reason, confidence, status, created_at)
          values (?, ?, ?, ?, 'pending', ?)
          """, new String[] {"id"});
      ps.setLong(1, primaryAssetId);
      ps.setLong(2, candidateAssetId);
      ps.setString(3, reason);
      ps.setInt(4, confidence);
      ps.setTimestamp(5, Timestamp.from(Instant.now()));
      return ps;
    }, keyHolder);
    return mergeCandidate(keyHolder.getKey().longValue());
  }

  public List<MergeCandidate> mergeCandidates() {
    return jdbcTemplate.query("""
        select id, primary_asset_id, candidate_asset_id, reason, confidence, status
        from asset_merge_candidates
        order by id desc
        """, AssetService::mergeCandidate);
  }

  public MergeCandidate acceptMergeCandidate(long id) {
    jdbcTemplate.update("update asset_merge_candidates set status = 'accepted' where id = ?", id);
    return mergeCandidate(id);
  }

  public MergeCandidate rejectMergeCandidate(long id) {
    jdbcTemplate.update("update asset_merge_candidates set status = 'rejected' where id = ?", id);
    return mergeCandidate(id);
  }

  private AssetSourceBinding source(long id) {
    return jdbcTemplate.queryForObject("""
        select id, asset_id, source_type, source_id, source_key, confidence, last_seen_at
        from asset_source_bindings
        where id = ?
        """, AssetService::source, id);
  }

  private MergeCandidate mergeCandidate(long id) {
    return jdbcTemplate.queryForObject("""
        select id, primary_asset_id, candidate_asset_id, reason, confidence, status
        from asset_merge_candidates
        where id = ?
        """, AssetService::mergeCandidate, id);
  }

  private static Asset asset(ResultSet rs, int rowNum) throws SQLException {
    return new Asset(
        rs.getLong("id"),
        rs.getString("asset_uid"),
        rs.getString("name"),
        AssetType.valueOf(rs.getString("asset_type")),
        rs.getString("management_ip"),
        rs.getString("location"),
        rs.getString("description"),
        rs.getString("status"),
        instant(rs.getTimestamp("first_seen_at")),
        instant(rs.getTimestamp("last_seen_at")));
  }

  private static AssetSourceBinding source(ResultSet rs, int rowNum) throws SQLException {
    return new AssetSourceBinding(
        rs.getLong("id"),
        rs.getLong("asset_id"),
        SourceType.valueOf(rs.getString("source_type")),
        rs.getString("source_id"),
        rs.getString("source_key"),
        rs.getInt("confidence"),
        instant(rs.getTimestamp("last_seen_at")));
  }

  private static MergeCandidate mergeCandidate(ResultSet rs, int rowNum) throws SQLException {
    return new MergeCandidate(
        rs.getLong("id"),
        rs.getLong("primary_asset_id"),
        rs.getLong("candidate_asset_id"),
        rs.getString("reason"),
        rs.getInt("confidence"),
        MergeCandidateStatus.valueOf(rs.getString("status").toUpperCase()));
  }

  private static Instant instant(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toInstant();
  }

  @org.springframework.transaction.annotation.Transactional
  public AssetSourceBinding bindRouterSource(long assetId, String sourceId) {
    getAsset(assetId);
    if (sourceId == null || !sourceId.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,119}"))
      throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,"Invalid router source ID");
    var matches=jdbcTemplate.query("select asset_id from asset_source_bindings where source_type='SECURITY_ROUTER' and source_id=?",(rs,n)->rs.getLong(1),sourceId);
    if (!matches.isEmpty()) {
      if (matches.stream().anyMatch(id->id!=assetId)) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,"Router source is already bound to another asset");
      return sources(assetId).stream().filter(v->v.sourceType()==SourceType.SECURITY_ROUTER && v.sourceId().equals(sourceId)).findFirst().orElseThrow();
    }
    return bindSource(assetId,SourceType.SECURITY_ROUTER,sourceId,"syslog-tls",100);
  }

  @org.springframework.transaction.annotation.Transactional
  public AssetSourceBinding bindSyslogSource(long assetId, String sourceId) {
    var asset = getAsset(assetId);
    if (sourceId == null || !sourceId.equals(asset.managementIp()))
      throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,
          "Syslog source must match the asset management IP");
    var matches = jdbcTemplate.query("select asset_id from asset_source_bindings where source_type='SYSLOG' and source_id=?",
        (rs, n) -> rs.getLong(1), sourceId);
    if (matches.stream().anyMatch(id -> id != assetId))
      throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
          "Syslog source is already bound to another asset");
    return sources(assetId).stream().filter(v -> v.sourceType() == SourceType.SYSLOG && v.sourceId().equals(sourceId))
        .findFirst().orElseGet(() -> bindSource(assetId, SourceType.SYSLOG, sourceId, "syslog-udp", 70));
  }

  private static String normalizeRequired(String value) {
    return value == null ? null : value.trim();
  }

  private static String normalizeOptional(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return value.trim();
  }
}
