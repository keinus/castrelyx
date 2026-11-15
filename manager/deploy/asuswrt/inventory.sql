CREATE TABLE IF NOT EXISTS {database}.manager_asuswrt_inventory (
    source_id String,
    section LowCardinality(String),
    observed_at DateTime64(3, 'UTC'),
    payload String
) ENGINE = ReplacingMergeTree(observed_at)
ORDER BY (source_id, section)
TTL toDateTime(observed_at) + INTERVAL 7 DAY DELETE;

CREATE TABLE IF NOT EXISTS {database}.manager_asuswrt_security (
    source_id String,
    event_id FixedString(64),
    event_at Nullable(DateTime64(3, 'UTC')),
    observed_at DateTime64(3, 'UTC'),
    level LowCardinality(String),
    message String
) ENGINE = ReplacingMergeTree(observed_at)
ORDER BY (source_id, event_id);

CREATE TABLE IF NOT EXISTS {database}.manager_asuswrt_connection_snapshots (
    source_id String,
    observed_at DateTime64(3, 'UTC'),
    payload String
) ENGINE = MergeTree
PARTITION BY toDate(observed_at)
ORDER BY (observed_at, source_id)
TTL toDateTime(observed_at) + INTERVAL 10 MINUTE DELETE
SETTINGS merge_with_ttl_timeout = 60;
