-- Incidents and their evidence outlive the thirty-day hunt queue. An absorbed
-- incident keeps its public ID so links already sent to the on-call team work.
create table security_incidents (
  id varchar(36) primary key,
  case_id varchar(36) unique,
  merged_into varchar(36) null,
  title varchar(512) not null,
  asset_uid varchar(120) not null,
  asset_name varchar(255) null,
  destination_ip varchar(80) not null,
  flow_count integer not null,
  first_seen_at timestamp(3) not null,
  last_seen_at timestamp(3) not null,
  opened_at timestamp(3) not null,
  status varchar(20) not null default 'OPEN',
  acknowledged_by varchar(120) null,
  resolved_by varchar(120) null,
  match_json longtext not null,
  foreign key (merged_into) references security_incidents(id)
);
create index idx_security_incidents_queue on security_incidents(merged_into,status,last_seen_at);
create index idx_security_incidents_latest on security_incidents(merged_into,last_seen_at,opened_at,id);

-- One durable opening notification per incident, including delivery attempts
-- and a fenced claim for recovery if the sending Manager stops mid-request.
create table security_incident_notifications (
  incident_id varchar(36) primary key,
  status varchar(16) not null default 'PENDING',
  attempts integer not null default 0,
  next_attempt_at timestamp(3) not null,
  lease_token varchar(36) null,
  lease_until timestamp(3) null,
  sent_at timestamp(3) null,
  last_error varchar(240) null,
  payload_json longtext null,
  foreign key (incident_id) references security_incidents(id) on delete cascade
);
create index idx_security_notifications_due on security_incident_notifications(status,next_attempt_at);
create index idx_security_notifications_lease on security_incident_notifications(status,lease_until);
