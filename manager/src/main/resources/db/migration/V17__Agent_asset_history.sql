alter table agent_binding_observations
  add column management_ip varchar(45);
alter table agent_binding_observations
  add column address_conflicted boolean not null default false;

create table hunt_agent_binding_history (
  source_id varchar(255) not null,
  asset_id bigint not null,
  bound_at timestamp(3) not null,
  until_at timestamp(3) null,
  primary key (source_id, bound_at, asset_id),
  foreign key (asset_id) references assets(id) on delete cascade
);
create index idx_hunt_agent_binding_until on hunt_agent_binding_history(until_at, bound_at);

create table hunt_agent_address_history (
  source_id varchar(255) not null,
  asset_id bigint not null,
  address_scope varchar(64) not null default 'identity',
  ip_address varchar(45) not null,
  valid_from timestamp(3) not null,
  valid_until timestamp(3) not null,
  primary key (source_id, address_scope, ip_address, valid_from),
  foreign key (asset_id) references assets(id) on delete cascade
);
create index idx_hunt_agent_address_lookup on hunt_agent_address_history(ip_address, valid_until, valid_from);
create index idx_hunt_agent_address_expiry on hunt_agent_address_history(valid_until);

create table hunt_agent_interface_observations (
  source_id varchar(255) not null,
  address_scope varchar(64) not null,
  asset_id bigint not null,
  observed_at timestamp(3) not null,
  snapshot_digest varchar(64) not null,
  conflicted boolean not null,
  primary key (source_id, address_scope),
  foreign key (asset_id) references assets(id) on delete cascade
);
create index idx_hunt_agent_interface_expiry on hunt_agent_interface_observations(observed_at);

-- An existing Agent owner is copied only if the authenticated observation already agrees.
insert into hunt_agent_binding_history(source_id, asset_id, bound_at, until_at)
select b.source_id, b.asset_id, b.attributed_since, null
from asset_source_bindings b
join assets a on a.id = b.asset_id
join agent_binding_observations o on o.source_id = b.source_id and o.asset_uid = a.asset_uid
where b.source_type = 'AGENT' and b.source_key = 'transformed-agent' and o.conflicted = false;
