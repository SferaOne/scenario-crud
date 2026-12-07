package dev.temporalwork.manager;


import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;

import static dev.temporalwork.manager.JsonValues.JSON;

final class ScenarioStore {
    private static final String VERSION_COLUMNS = """
            v.scenario_id, v.version, v.entry, v.sha256, v.release_sha256, v.validation_error, v.created_at, v.validated_at,
            case when v.state='VALIDATED' and v.release_sha256 is null
                 then case when v.validation_error is null then 'DRAFT' else 'INVALID' end
                 else v.state end as state,
            (select d.id from managed_scenario_deployment d where d.scenario_id=v.scenario_id and d.version=v.version) as deployment_id
            """;
    private static final String DEPLOYMENT_COLUMNS = "id, scenario_id, version, state, desired_state, details, error, updated_at";
    private final DataSource dataSource;

    record Source(String entry, byte[] bytes) {}
    record Revision(String entry, String state, byte[] source, byte[] release) {}
    record StoredArtifact(String entry, String sha256, byte[] bytes) {}

    ScenarioStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    private Connection connect() throws SQLException {
        return dataSource.getConnection();
    }

    boolean ready() {
        try (var db = connect()) {
            return db.isValid(2);
        } catch (SQLException failure) {
            return false;
        }
    }

    ObjectNode connectionOverrides() throws SQLException {
        var result = JSON.objectNode();
        try (var db = connect(); var sql = db.createStatement();
             var rows = sql.executeQuery("""
                     select name, coalesce(settings, jsonb_build_object('base-url', base_url))::text as settings
                     from managed_service_connection
                     """)) {
            while (rows.next()) result.set(rows.getString("name"), catalogJson(rows.getString("settings")));
        }
        return result;
    }

    void saveConnection(String name, ObjectNode settings) throws SQLException {
        try (var db = connect()) {
            saveConnection(db, name, settings);
        }
    }

    private static void saveConnection(Connection db, String name, ObjectNode settings) throws SQLException {
        try (var sql = statement(db, """
                insert into managed_service_connection(name, settings) values (?,?::jsonb)
                on conflict (name) do update set settings=excluded.settings, base_url=null
                """, name, settings.toString())) {
            sql.executeUpdate();
        }
    }

    void removeConnection(String name) throws SQLException {
        try (var db = connect(); var sql = statement(db, "delete from managed_service_connection where name=?", name)) {
            if (sql.executeUpdate() == 0) throw missing("Connection override");
        }
    }

    ObjectNode serviceMethods() throws SQLException {
        var result = JSON.objectNode();
        try (var db = connect(); var sql = db.createStatement();
             var rows = sql.executeQuery("select service_name, name, settings::text from managed_service_method order by service_name, name")) {
            while (rows.next()) {
                result.withObjectProperty(rows.getString(1)).set(rows.getString(2), catalogJson(rows.getString(3)));
            }
        }
        return result;
    }

    void saveServiceMethod(String service, String name, ObjectNode settings) throws SQLException {
        try (var db = connect()) {
            saveServiceMethod(db, service, name, settings, true);
        }
    }

    void importServiceMethods(String service, ObjectNode newService, Map<String, ObjectNode> methods,
                              boolean replaceExisting) throws SQLException {
        transaction(db -> {
            if (newService != null) saveConnection(db, service, newService);
            for (var method : methods.entrySet()) {
                saveServiceMethod(db, service, method.getKey(), method.getValue(), replaceExisting);
            }
            return null;
        });
    }

    private static void saveServiceMethod(Connection db, String service, String name, ObjectNode settings,
                                          boolean replaceExisting) throws SQLException {
        String conflict = replaceExisting ? "do update set settings=excluded.settings" : "do nothing";
        try (var sql = statement(db, """
                insert into managed_service_method(service_name, name, settings) values (?,?,?::jsonb)
                on conflict (service_name, name)
                """ + conflict, service, name, settings.toString())) {
            if (sql.executeUpdate() == 0) throw new ManagerError(409, "Service method already exists: " + name);
        }
    }

    void removeServiceMethod(String service, String name) throws SQLException {
        try (var db = connect(); var sql = statement(db, "delete from managed_service_method where service_name=? and name=?", service, name)) {
            if (sql.executeUpdate() == 0) throw missing("Service method");
        }
    }

    private static JsonNode catalogJson(String json) throws SQLException {
        try {
            return Documents.JSON.readTree(json);
        } catch (IOException failure) {
            throw new SQLException("Invalid service catalog settings", failure);
        }
    }

    List<ObjectNode> scenarios() throws SQLException {
        var result = new ArrayList<ObjectNode>();
        try (var db = connect(); var sql = db.createStatement(); var rows = sql.executeQuery("""
                select s.id, s.name, s.created_at, s.archived_at, max(v.version) as latest_version
                from managed_scenario s join managed_scenario_version v on v.scenario_id=s.id
                where s.archived_at is null group by s.id order by s.created_at desc limit 500
                """)) {
            while (rows.next()) result.add(scenario(rows));
        }
        return result;
    }

    ObjectNode scenario(UUID id) throws SQLException {
        try (var db = connect()) {
            return getScenario(db, id);
        }
    }

    ObjectNode create(String name, Source source) throws SQLException {
        UUID id = UUID.randomUUID();
        return transaction(db -> {
            try (var insert = statement(db, "insert into managed_scenario(id,name) values (?,?)", id, name)) {
                insert.executeUpdate();
            }
            putVersion(db, id, 1, source);
            return getScenario(db, id);
        });
    }

    ObjectNode rename(UUID id, String name) throws SQLException {
        return transaction(db -> {
            lockScenario(db, id);
            try (var update = statement(db, "update managed_scenario set name=? where id=?", name, id)) {
                update.executeUpdate();
            }
            return getScenario(db, id);
        });
    }

    void archive(UUID id) throws SQLException {
        try (var db = connect();
             var update = statement(db, "update managed_scenario set archived_at=coalesce(archived_at,now()) where id=?", id)) {
            if (update.executeUpdate() == 0) throw missing("Scenario");
        }
    }

    ObjectNode addVersion(UUID id, Source source) throws SQLException {
        return transaction(db -> {
            lockScenario(db, id);
            int number;
            try (var sql = statement(db, "select coalesce(max(version),0) + 1 from managed_scenario_version where scenario_id=?", id);
                 var rows = sql.executeQuery()) {
                rows.next();
                number = rows.getInt(1);
            }
            putVersion(db, id, number, source);
            return getVersion(db, id, number);
        });
    }

    List<ObjectNode> versions(UUID id) throws SQLException {
        var result = new ArrayList<ObjectNode>();
        try (var db = connect();
             var sql = statement(db, "select " + VERSION_COLUMNS + " from managed_scenario_version v where v.scenario_id=? order by v.version desc", id);
             var rows = sql.executeQuery()) {
            while (rows.next()) result.add(version(rows));
        }
        if (result.isEmpty()) throw missing("Scenario");
        return result;
    }

    ObjectNode version(UUID id, int version) throws SQLException {
        try (var db = connect()) {
            return getVersion(db, id, version);
        }
    }

    Revision revision(UUID id, int version, boolean compiled) throws SQLException {
        String column = compiled ? "release" : "source";
        try (var db = connect();
             var sql = statement(db, "select " + VERSION_COLUMNS + "," + column
                     + " from managed_scenario_version v where v.scenario_id=? and v.version=?", id, version);
             var rows = sql.executeQuery()) {
            if (!rows.next()) throw missing("Version");
            return new Revision(rows.getString("entry"), rows.getString("state"),
                    compiled ? null : rows.getBytes("source"),
                    compiled ? rows.getBytes("release") : null);
        }
    }

    ObjectNode recordValidation(UUID id, int version, Map<String, byte[]> packages, String error) throws SQLException {
        return transaction(db -> {
            lockScenario(db, id);
            var current = getVersion(db, id, version);
            if ("VALIDATED".equals(current.path("state").asText())) return current;
            String root = current.path("entry").asText();
            byte[] main = packages.get(root);
            if (main == null) {
                try (var update = statement(db, """
                        update managed_scenario_version
                        set validation_error=?, state=case when release is null then 'INVALID' else state end,
                            validated_at=now() where scenario_id=? and version=?
                        """, error, id, version)) {
                    update.executeUpdate();
                }
            } else {
                try (var update = statement(db, """
                        update managed_scenario_version set release=?, release_sha256=?,
                            validation_error=null, state='VALIDATED', validated_at=now()
                        where scenario_id=? and version=?
                        """, main, digest(main), id, version)) {
                    update.executeUpdate();
                }
                for (var entry : packages.entrySet()) {
                    if (entry.getKey().equals(root)) continue;
                    try (var insert = statement(db, """
                            insert into managed_scenario_worker_package(scenario_id,version,entry,sha256,content)
                            values (?,?,?,?,?)
                            """, id, version, entry.getKey(), digest(entry.getValue()), entry.getValue())) {
                        insert.executeUpdate();
                    }
                }
            }
            return getVersion(db, id, version);
        });
    }

    StoredArtifact artifact(UUID id, int version, String requestedEntry) throws SQLException {
        try (var db = connect()) {
            var revision = getVersion(db, id, version);
            requireRelease(revision);
            String root = revision.path("entry").asText();
            String entry = requestedEntry == null ? root : requestedEntry;
            String query = entry.equals(root) ? """
                    select release_sha256, release from managed_scenario_version
                    where scenario_id=? and version=? and entry=?
                    """ : """
                    select sha256, content from managed_scenario_worker_package
                    where scenario_id=? and version=? and entry=?
                    """;
            try (var sql = statement(db, query, id, version, entry); var rows = sql.executeQuery()) {
                if (!rows.next()) throw missing("Validated worker package");
                return new StoredArtifact(entry, rows.getString(1), rows.getBytes(2));
            }
        }
    }

    List<ScenarioApi.Artifact> artifacts(UUID id, int version) throws SQLException {
        try (var db = connect()) {
            return artifacts(db, id, version);
        }
    }

    private static List<ScenarioApi.Artifact> artifacts(Connection db, UUID id, int version) throws SQLException {
        var revision = getVersion(db, id, version);
        requireRelease(revision);
        String root = revision.path("entry").asText();
        var result = new ArrayList<ScenarioApi.Artifact>();
        result.add(new ScenarioApi.Artifact(root, WorkerPackage.queue(id, version, root),
                revision.path("release_sha256").asText()));
        try (var sql = statement(db, """
                select entry,sha256 from managed_scenario_worker_package where scenario_id=? and version=? order by entry
                """, id, version); var rows = sql.executeQuery()) {
            while (rows.next()) {
                String entry = rows.getString(1);
                result.add(new ScenarioApi.Artifact(entry, WorkerPackage.queue(id, version, entry), rows.getString(2)));
            }
        }
        return result;
    }

    private static void requireRelease(ObjectNode version) {
        if (!"VALIDATED".equals(version.path("state").asText())) {
            throw new ManagerError(409, "Validate this exact version to obtain its worker packages");
        }
    }

    ObjectNode publish(UUID scenario, int version) throws SQLException {
        UUID id = transaction(db -> {
            lockScenario(db, scenario);
            requireRelease(getVersion(db, scenario, version));
            try (var query = statement(db, """
                    insert into managed_scenario_deployment(id,scenario_id,version,state,desired_state)
                    values (?,?,?,'QUEUED','RUNNING')
                    on conflict (scenario_id,version) do update set desired_state='RUNNING',
                        state=case when managed_scenario_deployment.state in ('FAILED','STOPPED')
                                   then 'QUEUED' else managed_scenario_deployment.state end,
                        error=null, updated_at=now()
                    returning id
                    """, UUID.randomUUID(), scenario, version); var rows = query.executeQuery()) {
                rows.next();
                return rows.getObject(1, UUID.class);
            }
        });
        return deployment(id);
    }

    ObjectNode stop(UUID id) throws SQLException {
        try (var db = connect(); var sql = statement(db, """
                update managed_scenario_deployment set desired_state='STOPPED', updated_at=now() where id=?
                """, id)) {
            if (sql.executeUpdate() == 0) throw missing("Deployment");
        }
        return deployment(id);
    }

    ObjectNode deployment(UUID id) throws SQLException {
        try (var db = connect(); var sql = statement(db,
                "select " + DEPLOYMENT_COLUMNS + " from managed_scenario_deployment where id=?", id);
             var rows = sql.executeQuery()) {
            if (!rows.next()) throw missing("Deployment");
            var result = Documents.JSON.createObjectNode();
            result.put("id", rows.getString("id")).put("scenario_id", rows.getString("scenario_id"))
                    .put("version", rows.getInt("version")).put("state", rows.getString("state"))
                    .put("desired_state", rows.getString("desired_state"))
                    .put("error", rows.getString("error")).put("updated_at", rows.getString("updated_at"));
            String details = rows.getString("details");
            if (details != null) {
                try {
                    JsonNode tree = Documents.JSON.readTree(details);
                    result.set("workers", tree);
                } catch (IOException failure) {
                    throw new SQLException("Invalid stored worker details", failure);
                }
            }
            return result;
        }
    }

    ObjectNode observe(UUID id, ScenarioApi.Observation observation) throws SQLException {
        transaction(db -> {
            try (var lock = statement(db, """
                    select scenario_id,version,desired_state from managed_scenario_deployment where id=? for update
                    """, id); var row = lock.executeQuery()) {
                if (!row.next()) throw missing("Deployment");
                var state = observation.state();
                if (state == null || state == ScenarioApi.DeploymentState.QUEUED) {
                    throw new IllegalArgumentException("Report STARTING, READY, FAILED or STOPPED");
                }
                if (state == ScenarioApi.DeploymentState.STOPPED && !row.getString("desired_state").equals("STOPPED")) {
                    throw new ManagerError(409, "A stop request is required before reporting STOPPED");
                }
                if ((state == ScenarioApi.DeploymentState.STARTING || state == ScenarioApi.DeploymentState.READY)
                        && !row.getString("desired_state").equals("RUNNING")) {
                    throw new ManagerError(409, "A publication request is required to deploy workers");
                }
                var workers = observation.workers() == null ? List.<ScenarioApi.Worker>of() : observation.workers();
                if (state == ScenarioApi.DeploymentState.READY || !workers.isEmpty()) {
                    var all = artifacts(db, row.getObject("scenario_id", UUID.class), row.getInt("version"));
                    var expected = new java.util.HashMap<String, String>();
                    all.forEach(artifact -> expected.put(artifact.taskQueue(), artifact.sha256()));
                    for (var worker : workers) {
                        if (worker == null || worker.taskQueue() == null || worker.sha256() == null
                                || !worker.sha256().equals(expected.remove(worker.taskQueue()))) {
                            throw new IllegalArgumentException("Worker task queue and SHA-256 must match a package in this deployment");
                        }
                        if (worker.healthUrl() != null && !ConnectionDirectory.httpUrl(worker.healthUrl())) {
                            throw new IllegalArgumentException("Worker health_url must be an HTTP(S) URL");
                        }
                    }
                    if (state == ScenarioApi.DeploymentState.READY && !expected.isEmpty()) {
                        throw new IllegalArgumentException("Report a ready worker for every package");
                    }
                }
                if (observation.error() != null && observation.error().length() > 3500) {
                    throw new IllegalArgumentException("Deployment error exceeds 3500 characters");
                }
                try (var update = statement(db, """
                        update managed_scenario_deployment set state=?, details=?, error=?, updated_at=now() where id=?
                        """, state.name(), workers.isEmpty() ? null : Documents.JSON.valueToTree(workers).toString(),
                        observation.error(), id)) {
                    update.executeUpdate();
                }
            }
            return null;
        });
        return deployment(id);
    }

    private static void lockScenario(Connection db, UUID id) throws SQLException {
        try (var sql = statement(db, "select archived_at from managed_scenario where id=? for update", id);
             var rows = sql.executeQuery()) {
            if (!rows.next()) throw missing("Scenario");
            if (rows.getString(1) != null) throw new ManagerError(409, "Scenario is archived");
        }
    }

    ObjectNode documents(UUID id, int version) throws SQLException {
        try (var db = connect()) {
            byte[] source;
            try (var query = statement(db, """
                    select documents::text, case when documents is null then source end
                    from managed_scenario_version where scenario_id=? and version=?
                    """, id, version); var rows = query.executeQuery()) {
                if (!rows.next()) throw missing("Version");
                String documents = rows.getString(1);
                if (documents != null) return parseDocuments(documents);
                source = rows.getBytes(2);
            }
            ObjectNode documents = unpackDocuments(source);
            try (var update = statement(db, """
                    update managed_scenario_version set documents=?::jsonb
                    where scenario_id=? and version=? and documents is null
                    """, documents.toString(), id, version)) {
                update.executeUpdate();
            }
            return documents;
        }
    }

    private static ObjectNode parseDocuments(String json) throws SQLException {
        try {
            return (ObjectNode) Documents.JSON.readTree(json);
        } catch (java.io.IOException failure) {
            throw new SQLException("Unable to read stored scenario documents", failure);
        }
    }

    private static ObjectNode unpackDocuments(byte[] bytes) throws SQLException {
        try {
            return ScenarioDocuments.unpack(bytes);
        } catch (java.io.IOException failure) {
            throw new SQLException("Unable to unpack stored scenario documents", failure);
        }
    }

    private static void putVersion(Connection db, UUID id, int version, Source source) throws SQLException {
        try (var sql = statement(db, """
                insert into managed_scenario_version(scenario_id,version,entry,sha256,source,documents) values (?,?,?,?,?,?::jsonb)
                """, id, version, source.entry(), digest(source.bytes()), source.bytes(), unpackDocuments(source.bytes()).toString())) {
            sql.executeUpdate();
        }
    }

    private static ObjectNode getScenario(Connection db, UUID id) throws SQLException {
        try (var sql = statement(db, """
                select s.id,s.name,s.created_at,s.archived_at,max(v.version) as latest_version
                from managed_scenario s join managed_scenario_version v on v.scenario_id=s.id
                where s.id=? group by s.id
                """, id); var rows = sql.executeQuery()) {
            if (!rows.next()) throw missing("Scenario");
            return scenario(rows);
        }
    }

    private static ObjectNode getVersion(Connection db, UUID id, int version) throws SQLException {
        try (var sql = statement(db, "select " + VERSION_COLUMNS + " from managed_scenario_version v where v.scenario_id=? and v.version=?",
                id, version); var rows = sql.executeQuery()) {
            if (!rows.next()) throw missing("Version");
            return version(rows);
        }
    }

    private static ObjectNode scenario(ResultSet row) throws SQLException {
        return Documents.JSON.createObjectNode().put("id", row.getString("id")).put("name", row.getString("name"))
                .put("created_at", row.getString("created_at")).put("archived_at", row.getString("archived_at"))
                .put("latest_version", row.getInt("latest_version"));
    }

    private static ObjectNode version(ResultSet row) throws SQLException {
        return Documents.JSON.createObjectNode().put("scenario_id", row.getString("scenario_id"))
                .put("version", row.getInt("version")).put("entry", row.getString("entry"))
                .put("sha256", row.getString("sha256")).put("state", row.getString("state"))
                .put("validation_error", row.getString("validation_error"))
                .put("created_at", row.getString("created_at")).put("validated_at", row.getString("validated_at"))
                .put("deployment_id", row.getString("deployment_id"))
                .put("release_sha256", row.getString("release_sha256"));
    }

    private static ManagerError missing(String type) { return new ManagerError(404, type + " not found"); }

    private static PreparedStatement statement(Connection db, String sql, Object... values) throws SQLException {
        var prepared = db.prepareStatement(sql);
        for (int index = 0; index < values.length; index++) {
            Object value = values[index];
            if (value instanceof byte[] bytes) prepared.setBytes(index + 1, bytes);
            else prepared.setObject(index + 1, value);
        }
        return prepared;
    }

    private <T> T transaction(Transaction<T> work) throws SQLException {
        try (var db = connect()) {
            db.setAutoCommit(false);
            try {
                T result = work.execute(db);
                db.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                db.rollback();
                throw failure;
            }
        }
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @FunctionalInterface private interface Transaction<T> { T execute(Connection connection) throws SQLException; }
}
