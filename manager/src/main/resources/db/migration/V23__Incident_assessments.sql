-- Preserve the public incident and its opening decision when new evidence changes attribution.
alter table security_incidents modify column asset_uid varchar(120) null;
alter table security_incidents modify column destination_ip varchar(80) null;
alter table security_incidents modify column flow_count integer null;
alter table security_incidents add column detection_kind varchar(48) not null default 'IP_PERIODIC';
alter table security_incidents add column subject_type varchar(32) not null default 'ip';
alter table security_incidents add column subject_value varchar(512) null;
alter table security_incidents add column evidence_count integer null;
alter table security_incidents add column initial_priority varchar(8) not null default 'P1';
alter table security_incidents add column initial_asset_uid varchar(120) null;
alter table security_incidents add column current_priority varchar(8) not null default 'P1';
alter table security_incidents add column attribution varchar(32) not null default 'CONFIRMED';
alter table security_incidents add column assessment_version integer not null default 1;
alter table security_incidents add column assessed_at timestamp(3) null;
update security_incidents set subject_value=destination_ip, evidence_count=flow_count,
  initial_asset_uid=asset_uid, assessed_at=opened_at;

create table security_incident_assessments (
  incident_id varchar(36) not null,
  version integer not null,
  priority varchar(8) not null,
  attribution varchar(32) not null,
  asset_uid varchar(120) null,
  assessed_at timestamp(3) not null,
  reason varchar(240) not null,
  match_json longtext not null,
  primary key (incident_id, version),
  foreign key (incident_id) references security_incidents(id) on delete cascade
);
insert into security_incident_assessments(incident_id,version,priority,attribution,asset_uid,assessed_at,reason,match_json)
  select id,1,initial_priority,attribution,initial_asset_uid,opened_at,'최초 P1 판정',match_json from security_incidents;

alter table security_incident_notifications add column assessment_version integer not null default 1;
alter table security_incident_notifications add column send_started_at timestamp(3) null;
-- V21 wrote the payload before issuing HTTP. These claims may already have reached their receiver.
update security_incident_notifications set send_started_at=next_attempt_at
  where status='SENDING' and payload_json is not null;
update security_incident_notifications set status='UNCERTAIN', lease_token=null, lease_until=null
  where status='RETRY' and last_error in ('Webhook transport failed','Webhook delivery interrupted');
