create table agent_binding_observations (
  source_id varchar(255) primary key,
  observed_at timestamp(3) not null,
  asset_uid varchar(120),
  conflicted boolean not null default false
);
