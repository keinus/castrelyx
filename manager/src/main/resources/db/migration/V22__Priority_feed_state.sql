create table hunt_priority_feed_state (
  source_id char(64) primary key,
  first_observed_at timestamp(3) not null,
  last_attempt_at timestamp(3) null,
  last_success_at timestamp(3) null,
  next_poll_at timestamp(3) not null,
  healthy boolean not null default false,
  etag varchar(512) null,
  last_modified varchar(128) null,
  snapshot_json longtext null,
  last_error varchar(240) null,
  lease_token varchar(36) null,
  lease_until timestamp(3) null,
  outage_alert_id bigint null,
  foreign key (outage_alert_id) references alert_instances(id) on delete set null
);

insert into alert_rules(name,rule_type,severity,expression_json,enabled)
select '공개 위협 피드 수신 중단','public_feed_unavailable','WARNING','{}',true
where not exists (select 1 from alert_rules where rule_type='public_feed_unavailable');
