-- Publication holds hunt_priority_state's lock while updating the case, its decisions and the checkpoint.
create table hunt_priority_followups (
  case_id varchar(36) primary key,
  detector varchar(80) not null,
  source_id varchar(300) not null,
  asset_uid varchar(255) null,
  indicator_key char(64) null,
  priority varchar(8) not null,
  disputed boolean not null,
  evidence_key char(64) not null,
  direct_key char(64) not null,
  evidence_at timestamp(3) not null,
  window_from timestamp(3) not null,
  window_end timestamp(3) not null,
  covered_until timestamp(3) null,
  follow_status varchar(32) not null,
  decision_reason varchar(48) not null,
  decision_at timestamp(3) not null,
  next_check_at timestamp(3) null,
  prior_visit_eligible boolean not null,
  prior_visit_checked_at timestamp(3) null,
  foreign key (case_id) references hunt_priority_cases(id) on delete cascade
);
create index idx_hunt_follow_due on hunt_priority_followups(next_check_at,case_id);
create index idx_hunt_follow_scope on hunt_priority_followups(detector,source_id,follow_status,window_end);
create index idx_hunt_follow_prior_visit on hunt_priority_followups(prior_visit_eligible,prior_visit_checked_at,case_id);
create index idx_hunt_follow_evidence on hunt_priority_followups(evidence_at,case_id);
create index idx_hunt_case_changed on hunt_priority_cases(merged_into,priority,changed_at);
create index idx_hunt_unresolved_incidents on security_incidents(merged_into,current_priority,status);

-- Keep disjoint verified segments when historical receipt windows arrive in reverse chronological order.
create table hunt_priority_followup_windows (
  case_id varchar(36) not null,
  range_from timestamp(3) not null,
  range_until timestamp(3) not null,
  primary key (case_id,range_from),
  foreign key (case_id) references hunt_priority_cases(id) on delete cascade
);

-- Versions are global and retain their identity when two previously separate cases merge.
create table hunt_priority_followup_history (
  version bigint auto_increment primary key,
  case_id varchar(36) not null,
  follow_status varchar(32) not null,
  checked_at timestamp(3) not null,
  actor varchar(32) not null default 'Castrelyx',
  detector varchar(80) not null,
  source_id varchar(300) not null,
  asset_uid varchar(255) null,
  priority varchar(8) not null,
  window_from timestamp(3) not null,
  window_end timestamp(3) not null,
  coverage_status varchar(48) not null,
  coverage_from timestamp(3) null,
  coverage_until timestamp(3) null,
  decision_message text not null,
  evidence_json longtext null,
  gaps_json longtext null,
  foreign key (case_id) references hunt_priority_cases(id) on delete cascade
);
create index idx_hunt_follow_history on hunt_priority_followup_history(case_id,checked_at,version);
create index idx_hunt_follow_expiry on hunt_priority_followup_history(checked_at);
