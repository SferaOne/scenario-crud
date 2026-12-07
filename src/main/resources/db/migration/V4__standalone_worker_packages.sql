alter table managed_scenario_version
    add column release_sha256 char(64) check (release_sha256 is null or (state = 'VALIDATED' and release_sha256 ~ '^[0-9a-f]{64}$'));

create table managed_scenario_worker_package (
    scenario_id uuid not null,
    version integer not null,
    entry text not null,
    sha256 char(64) not null check (sha256 ~ '^[0-9a-f]{64}$'),
    content bytea not null,
    primary key (scenario_id, version, entry),
    foreign key (scenario_id, version) references managed_scenario_version(scenario_id, version)
);

alter table managed_scenario_deployment add column desired_state text not null default 'RUNNING'
    check (desired_state in ('RUNNING', 'STOPPED'));

update managed_scenario_deployment
set state = 'FAILED', desired_state = 'STOPPED',
    error = 'Local deployment requires republishing as a standalone worker package'
where state in ('QUEUED', 'STARTING', 'READY');

update managed_scenario_deployment set desired_state = 'STOPPED' where state = 'STOPPED';
