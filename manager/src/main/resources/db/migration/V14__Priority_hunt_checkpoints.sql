create table hunt_priority_worker (
  id integer primary key,
  lease_id varchar(36),
  lease_until timestamp(3)
);
insert into hunt_priority_worker (id) values (1);

create table hunt_priority_windows (
  scope_id char(64) primary key,
  last_attempt_at timestamp(3) not null,
  live_until timestamp(3),
  replay_before timestamp(3),
  replay_floor timestamp(3),
  replay_finished_at timestamp(3),
  replay_seconds integer not null,
  replay_incomplete boolean not null,
  coverage_complete boolean not null
);
create index idx_hunt_priority_window_age on hunt_priority_windows(last_attempt_at);
