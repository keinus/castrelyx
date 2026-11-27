-- Existing bindings have no verified ownership history before this migration.
alter table asset_source_bindings
  add column attributed_since timestamp(3) not null default current_timestamp(3);
