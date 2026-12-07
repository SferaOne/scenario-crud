alter table managed_scenario_version
    add column documents jsonb,
    add constraint managed_scenario_version_documents_object
        check (documents is null or jsonb_typeof(documents) = 'object');
