create table hunt_priority_intel_sightings (
  source_id char(64) not null,
  indicator_version char(64) not null,
  first_seen_at timestamp(3) not null,
  last_seen_at timestamp(3) not null,
  primary key (source_id,indicator_version)
);
create index idx_hunt_priority_intel_age on hunt_priority_intel_sightings(last_seen_at);
