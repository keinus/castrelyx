create table hunt_priority_state (
  id integer primary key,
  scan_status varchar(32) not null,
  scan_message varchar(2000) not null,
  last_attempt_at timestamp(3) null,
  last_success_at timestamp(3) null
);
insert into hunt_priority_state(id,scan_status,scan_message)
values(1,'WAITING','첫 자동 헌팅 실행을 기다리고 있습니다.');

create table hunt_priority_cases (
  id varchar(36) primary key,
  group_key varchar(64) not null,
  first_seen_at timestamp(3) not null,
  last_seen_at timestamp(3) not null,
  priority varchar(8) not null,
  asset_key varchar(64),
  match_json longtext,
  flow_ids_json longtext,
  merged_into varchar(36),
  foreign key (merged_into) references hunt_priority_cases(id) on delete cascade
);
create index idx_priority_group on hunt_priority_cases(group_key,merged_into,last_seen_at);
create index idx_priority_list on hunt_priority_cases(merged_into,priority,last_seen_at);
create index idx_priority_asset on hunt_priority_cases(asset_key,merged_into,priority,last_seen_at);

create table hunt_priority_investigations (
  case_id varchar(36) not null,
  owner_id bigint not null,
  investigation_id varchar(36) not null,
  primary key (case_id,owner_id),
  foreign key (case_id) references hunt_priority_cases(id) on delete cascade,
  foreign key (investigation_id) references hunt_resources(id) on delete cascade
);

-- Automatic evidence records its originating priority case in the immutable snapshot.
alter table hunt_evidence modify column query_job_id varchar(36) null;
