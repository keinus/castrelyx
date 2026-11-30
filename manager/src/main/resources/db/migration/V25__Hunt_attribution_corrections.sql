-- Preserve which observations were superseded by a verified later attribution.
create table hunt_priority_disputes (
  case_id varchar(36) not null,
  evidence_key char(64) not null,
  resolved_at timestamp(3) null,
  primary key (case_id,evidence_key),
  foreign key (case_id) references hunt_priority_cases(id) on delete cascade
);

create table hunt_priority_disputed_origins (
  case_id varchar(36) not null,
  origin_key char(64) not null,
  primary key (case_id,origin_key),
  foreign key (case_id) references hunt_priority_cases(id) on delete cascade
);

-- Before the verified account detector, 4672 or an earlier session could contribute to a P1.
update hunt_priority_cases set priority='P2', change_reason='계정 권한 근거 재확인',changed_at=current_timestamp(3),
  match_json=replace(replace(match_json,'"priority":"P1"','"priority":"P2"'),'"confidence":"HIGH"','"confidence":"MEDIUM"')
  where merged_into is null and priority='P1' and match_json like '%"detectionKind":"ACCOUNT_SEQUENCE"%';
