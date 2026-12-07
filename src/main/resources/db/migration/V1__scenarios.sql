create table if not exists managed_scenario (
    id uuid primary key,
    name text not null check (length(name) between 1 and 160),
    created_at timestamptz not null default now(),
    archived_at timestamptz
);

create table if not exists managed_scenario_version (
    scenario_id uuid not null references managed_scenario(id),
    version integer not null check (version > 0),
    entry text not null,
    sha256 char(64) not null,
    source bytea not null,
    state text not null default 'DRAFT' check (state in ('DRAFT', 'INVALID', 'VALIDATED')),
    validation_error text,
    release bytea,
    created_at timestamptz not null default now(),
    validated_at timestamptz,
    primary key (scenario_id, version),
    check ((state = 'VALIDATED') = (release is not null))
);

create table if not exists managed_scenario_deployment (
    id uuid primary key,
    scenario_id uuid not null,
    version integer not null,
    state text not null check (state in ('QUEUED', 'STARTING', 'READY', 'FAILED', 'STOPPED')),
    details text,
    error text,
    updated_at timestamptz not null default now(),
    unique (scenario_id, version),
    foreign key (scenario_id, version) references managed_scenario_version(scenario_id, version)
);

create table if not exists managed_http_connection (
    name text primary key check (length(name) between 1 and 80),
    base_url text not null check (length(base_url) between 1 and 2000)
);
