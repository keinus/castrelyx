-- One durable retry cursor per detector scope and exact source identity.
create table hunt_priority_source_ledger (
  scope_id varchar(64) not null,
  source_key char(64) not null,
  source_id text not null,
  first_recorded_at timestamp(3) not null,
  latest_until timestamp(3) not null,
  last_retry_at timestamp(3) null,
  retry_after timestamp(3) null,
  retry_cursor timestamp(3) null,
  failures integer not null default 0,
  primary key (scope_id,source_key)
);
create index idx_hunt_source_retry on hunt_priority_source_ledger(scope_id,retry_after,last_retry_at);
create index idx_hunt_source_expiry on hunt_priority_source_ledger(latest_until);

-- Non-overlapping, half-open intervals. A confirmed slice can split a deferred interval in two.
create table hunt_priority_source_intervals (
  scope_id varchar(64) not null,
  source_key char(64) not null,
  range_from timestamp(3) not null,
  range_until timestamp(3) not null,
  coverage_state varchar(16) not null,
  primary key (scope_id,source_key,range_from),
  foreign key (scope_id,source_key) references hunt_priority_source_ledger(scope_id,source_key) on delete cascade
);
create index idx_hunt_source_clipped on hunt_priority_source_intervals(scope_id,source_key,coverage_state,range_until);
create index idx_hunt_source_interval_end on hunt_priority_source_intervals(range_until);
create index idx_hunt_source_interval_start on hunt_priority_source_intervals(range_from);
