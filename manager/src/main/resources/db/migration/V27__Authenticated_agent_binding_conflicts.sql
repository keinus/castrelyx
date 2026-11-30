-- Identity conflicts remain evidence for events observed before a source becomes reliable again.
create table hunt_agent_binding_conflicts (
  source_id varchar(255) not null,
  conflict_from timestamp(3) not null,
  until_at timestamp(3) null,
  review_after_id varchar(36) not null default '',
  reviewed_at timestamp(3) null,
  primary key (source_id, conflict_from)
);
create index idx_hunt_binding_conflict_until on hunt_agent_binding_conflicts(until_at,conflict_from);

insert into hunt_agent_binding_conflicts(source_id,conflict_from)
select source_id,observed_at from agent_binding_observations where conflicted=true;
