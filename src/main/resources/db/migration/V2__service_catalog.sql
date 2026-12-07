alter table managed_http_connection rename to managed_service_connection;
alter table managed_service_connection alter column base_url drop not null;
alter table managed_service_connection add column settings jsonb;
alter table managed_service_connection add constraint service_connection_definition
    check ((base_url is not null) <> (settings is not null));

create table managed_service_method (
    service_name text not null check (length(service_name) between 1 and 80),
    name text not null check (length(name) between 1 and 80),
    settings jsonb not null,
    primary key (service_name, name)
);
