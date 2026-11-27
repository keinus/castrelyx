alter table hunt_priority_state add column coverage_json longtext null;
alter table hunt_priority_cases add column change_reason varchar(100) null;
alter table hunt_priority_cases add column changed_at timestamp(3) null;
create table hunt_priority_groups (
  case_id varchar(36) not null,
  group_key varchar(64) not null,
  detector varchar(80) not null,
  primary key (case_id,group_key,detector),
  foreign key (case_id) references hunt_priority_cases(id) on delete cascade
);
create index idx_priority_member on hunt_priority_groups(group_key,detector,case_id);
create table hunt_priority_origins (
  case_id varchar(36) not null,
  origin_key varchar(64) not null,
  primary key (case_id,origin_key),
  foreign key (case_id) references hunt_priority_cases(id) on delete cascade
);
create index idx_priority_origin on hunt_priority_origins(origin_key,case_id);
alter table alert_instances add column origin_id varchar(240) null;
