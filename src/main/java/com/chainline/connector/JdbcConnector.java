package com.chainline.connector;

import com.chainline.config.ChainlineProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

@Component
public class JdbcConnector {
    private final ObjectMapper mapper;
    private final ChainlineProperties properties;
    private final Map<String, PooledSource> pools = new ConcurrentHashMap<>();

    public JdbcConnector(ObjectMapper mapper, ChainlineProperties properties) {
        this.mapper = mapper;
        this.properties = properties;
    }

    public StepResult execute(String connectionId, String kind, JsonNode connectionConfig, JsonNode step) {
        String dialect = normalizeKind(kind);
        try (Connection connection = open(connectionId, dialect, connectionConfig)) {
            int timeoutSec = Math.max(1, step.path("timeoutMs").asInt(connectionConfig.path("timeoutMs").asInt(properties.getDefaultTimeoutMs())) / 1000);
            connection.setNetworkTimeout(Runnable::run, timeoutSec * 1000);
            return executeOn(dialect, connection, step, timeoutSec);
        } catch (Exception ex) {
            return StepResult.fail(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(), null);
        }
    }

    public StepResult executeTransaction(String connectionId, String kind, JsonNode connectionConfig, JsonNode steps) {
        String dialect = normalizeKind(kind);
        try (Connection connection = open(connectionId, dialect, connectionConfig)) {
            connection.setAutoCommit(false);
            ObjectNode output = mapper.createObjectNode();
            ObjectNode results = output.putObject("steps");
            try {
                if (steps != null && steps.isArray()) {
                    for (JsonNode step : steps) {
                        int timeoutSec = Math.max(1, step.path("timeoutMs").asInt(connectionConfig.path("timeoutMs").asInt(properties.getDefaultTimeoutMs())) / 1000);
                        StepResult result = executeOn(dialect, connection, step, timeoutSec);
                        results.set(step.path("id").asText("step"), result.output() == null ? mapper.nullNode() : result.output());
                        if (!result.success()) {
                            connection.rollback();
                            return StepResult.fail(result.error(), output);
                        }
                    }
                }
                connection.commit();
                output.put("committed", true);
                return StepResult.ok(output);
            } catch (Exception ex) {
                connection.rollback();
                return StepResult.fail(ex.getMessage(), output);
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (Exception ex) {
            return StepResult.fail(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(), null);
        }
    }

    private StepResult executeOn(String dialect, Connection connection, JsonNode step, int timeoutSec) throws SQLException {
        String operation = step.path("operation").asText("table").toLowerCase(Locale.ROOT);
        return switch (operation) {
            case "table" -> table(dialect, connection, step.path("table"), timeoutSec);
            case "procedure", "storedprocedure", "stored_procedure" -> procedure(dialect, connection, step.path("procedure"), timeoutSec);
            case "query" -> query(connection, step, timeoutSec, true);
            case "execute" -> query(connection, step, timeoutSec, false);
            default -> StepResult.fail("Unsupported database operation: " + operation, null);
        };
    }

    public StepResult test(String connectionId, String kind, JsonNode connectionConfig) {
        String dialect = normalizeKind(kind);
        try (Connection connection = open(connectionId, dialect, connectionConfig);
                PreparedStatement statement = connection.prepareStatement(validationSql(dialect))) {
            statement.setQueryTimeout(Math.max(1, properties.getDefaultTimeoutMs() / 1000));
            try (ResultSet rs = statement.executeQuery()) {
                ObjectNode output = mapper.createObjectNode();
                output.put("ok", rs.next());
                output.put("dialect", dialect);
                return StepResult.ok(output);
            }
        } catch (Exception ex) {
            return StepResult.fail(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(), null);
        }
    }

    private StepResult table(String dialect, Connection connection, JsonNode table, int timeoutSec) throws SQLException {
        if (table == null || table.isMissingNode() || table.isNull()) {
            throw new IllegalArgumentException("Database table step requires a table object");
        }
        String action = table.path("action").asText("select").toLowerCase(Locale.ROOT);
        String qualified = SqlIdentifiers.qualify(dialect, textOrNull(table, "schema"), required(table, "name"));
        return switch (action) {
            case "select" -> select(dialect, connection, table, qualified, timeoutSec);
            case "insert" -> insert(dialect, connection, table, qualified, timeoutSec);
            case "update" -> update(dialect, connection, table, qualified, timeoutSec);
            case "upsert", "merge" -> upsert(dialect, connection, table, qualified, timeoutSec);
            case "delete" -> delete(dialect, connection, table, qualified, timeoutSec);
            default -> StepResult.fail("Unsupported table action: " + action, null);
        };
    }

    private StepResult select(String dialect, Connection connection, JsonNode table, String qualified, int timeoutSec)
            throws SQLException {
        List<String> columns = columns(table.get("columns"));
        String selectList = columns.isEmpty()
                ? "*"
                : String.join(", ", columns.stream().map(column -> SqlIdentifiers.quote(dialect, column)).toList());
        Where where = where(dialect, table.get("where"));
        Integer limit = table.has("limit") ? table.path("limit").asInt() : null;
        StringBuilder sql = new StringBuilder();
        if ("sqlserver".equals(dialect) && limit != null) {
            sql.append("SELECT TOP (").append(Math.max(0, limit)).append(") ").append(selectList);
        } else {
            sql.append("SELECT ").append(selectList);
        }
        sql.append(" FROM ").append(qualified).append(where.sql);
        if (limit != null && "oracle".equals(dialect)) {
            sql.append(" FETCH FIRST ").append(Math.max(0, limit)).append(" ROWS ONLY");
        } else if (limit != null && !"sqlserver".equals(dialect)) {
            sql.append(" LIMIT ").append(Math.max(0, limit));
        }
        return runQuery(connection, sql.toString(), where.params, timeoutSec);
    }

    private StepResult insert(String dialect, Connection connection, JsonNode table, String qualified, int timeoutSec)
            throws SQLException {
        JsonNode values = table.get("values");
        if (values != null && values.isArray()) {
            if (values.isEmpty()) {
                throw new IllegalArgumentException("Insert requires a non-empty values array");
            }
            int updated = 0;
            for (JsonNode row : values) {
                StepResult one = insertRow(dialect, connection, qualified, row, timeoutSec);
                if (!one.success()) {
                    return one;
                }
                updated += one.output().path("updateCount").asInt();
            }
            ObjectNode output = mapper.createObjectNode();
            output.put("updateCount", updated);
            output.put("rowCount", values.size());
            return StepResult.ok(output);
        }
        return insertRow(dialect, connection, qualified, values, timeoutSec);
    }

    private StepResult insertRow(String dialect, Connection connection, String qualified, JsonNode values, int timeoutSec)
            throws SQLException {
        if (values == null || !values.isObject() || values.isEmpty()) {
            throw new IllegalArgumentException("Insert requires a values object or array of objects");
        }
        List<String> columns = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        values.fields().forEachRemaining(entry -> {
            columns.add(SqlIdentifiers.require(entry.getKey(), "column"));
            params.add(jdbcValue(entry.getValue()));
        });
        String sql = "INSERT INTO " + qualified + " ("
                + String.join(", ", columns.stream().map(column -> SqlIdentifiers.quote(dialect, column)).toList())
                + ") VALUES ("
                + String.join(", ", columns.stream().map(column -> "?").toList())
                + ")";
        return runUpdate(connection, sql, params, timeoutSec);
    }

    private StepResult update(String dialect, Connection connection, JsonNode table, String qualified, int timeoutSec)
            throws SQLException {
        JsonNode values = table.get("values");
        if (values != null && values.isArray()) {
            return bulkUpdate(dialect, connection, table, qualified, timeoutSec);
        }
        if (values == null || !values.isObject() || values.isEmpty()) {
            throw new IllegalArgumentException("Update requires a values object or array");
        }
        Where where = where(dialect, table.get("where"));
        if (where.params.isEmpty()) {
            throw new IllegalArgumentException("Update requires a where clause");
        }
        List<String> assignments = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        values.fields().forEachRemaining(entry -> {
            assignments.add(SqlIdentifiers.quote(dialect, entry.getKey()) + " = ?");
            params.add(jdbcValue(entry.getValue()));
        });
        params.addAll(where.params);
        String sql = "UPDATE " + qualified + " SET " + String.join(", ", assignments) + where.sql;
        return runUpdate(connection, sql, params, timeoutSec);
    }

    private StepResult bulkUpdate(String dialect, Connection connection, JsonNode table, String qualified, int timeoutSec)
            throws SQLException {
        JsonNode rows = table.get("values");
        List<String> keys = columns(table.get("keys"));
        if (keys.isEmpty()) {
            throw new IllegalArgumentException("Bulk update requires keys");
        }
        int updated = 0;
        for (JsonNode row : rows) {
            if (!row.isObject()) {
                throw new IllegalArgumentException("Bulk update values must be objects");
            }
            ObjectNode copy = mapper.createObjectNode();
            ObjectNode where = mapper.createObjectNode();
            row.fields().forEachRemaining(entry -> {
                if (keys.contains(entry.getKey())) {
                    where.set(entry.getKey(), entry.getValue());
                } else {
                    copy.set(entry.getKey(), entry.getValue());
                }
            });
            ObjectNode one = table.deepCopy();
            one.set("values", copy);
            one.set("where", where);
            StepResult result = update(dialect, connection, one, qualified, timeoutSec);
            if (!result.success()) {
                return result;
            }
            updated += result.output().path("updateCount").asInt();
        }
        ObjectNode output = mapper.createObjectNode();
        output.put("updateCount", updated);
        output.put("rowCount", rows.size());
        return StepResult.ok(output);
    }

    private StepResult upsert(String dialect, Connection connection, JsonNode table, String qualified, int timeoutSec)
            throws SQLException {
        JsonNode values = table.get("values");
        if (values != null && values.isArray()) {
            int updated = 0;
            for (JsonNode row : values) {
                ObjectNode one = table.deepCopy();
                one.set("values", row);
                StepResult result = upsert(dialect, connection, one, qualified, timeoutSec);
                if (!result.success()) {
                    return result;
                }
                updated += result.output().path("updateCount").asInt();
            }
            ObjectNode output = mapper.createObjectNode();
            output.put("updateCount", updated);
            output.put("rowCount", values.size());
            return StepResult.ok(output);
        }
        if (values == null || !values.isObject() || values.isEmpty()) {
            throw new IllegalArgumentException("Upsert requires a values object or array of objects");
        }
        List<String> keys = columns(table.get("keys"));
        if (keys.isEmpty()) {
            throw new IllegalArgumentException("Upsert requires keys");
        }
        List<String> columns = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        values.fields().forEachRemaining(entry -> {
            columns.add(SqlIdentifiers.require(entry.getKey(), "column"));
            params.add(jdbcValue(entry.getValue()));
        });
        String columnSql = String.join(", ", columns.stream().map(column -> SqlIdentifiers.quote(dialect, column)).toList());
        String marks = String.join(", ", columns.stream().map(column -> "?").toList());
        String sql;
        if ("mysql".equals(dialect) || "h2".equals(dialect)) {
            List<String> updates = columns.stream()
                    .filter(column -> !keys.contains(column))
                    .map(column -> SqlIdentifiers.quote(dialect, column) + " = VALUES(" + SqlIdentifiers.quote(dialect, column) + ")")
                    .toList();
            sql = "INSERT INTO " + qualified + " (" + columnSql + ") VALUES (" + marks + ")"
                    + (updates.isEmpty() ? "" : " ON DUPLICATE KEY UPDATE " + String.join(", ", updates));
        } else if ("oracle".equals(dialect)) {
            String sourceCols = String.join(", ", columns.stream()
                    .map(column -> "? AS " + SqlIdentifiers.quote(dialect, column))
                    .toList());
            String on = String.join(" AND ", keys.stream()
                    .map(key -> "target." + SqlIdentifiers.quote(dialect, key) + " = source." + SqlIdentifiers.quote(dialect, key))
                    .toList());
            String updates = String.join(", ", columns.stream()
                    .filter(column -> !keys.contains(column))
                    .map(column -> "target." + SqlIdentifiers.quote(dialect, column) + " = source." + SqlIdentifiers.quote(dialect, column))
                    .toList());
            sql = "MERGE INTO " + qualified + " target USING (SELECT " + sourceCols + " FROM DUAL) source ON (" + on + ")"
                    + (updates.isBlank() ? "" : " WHEN MATCHED THEN UPDATE SET " + updates)
                    + " WHEN NOT MATCHED THEN INSERT (" + columnSql + ") VALUES ("
                    + String.join(", ", columns.stream().map(column -> "source." + SqlIdentifiers.quote(dialect, column)).toList())
                    + ")";
        } else {
            String on = String.join(" AND ", keys.stream()
                    .map(key -> "target." + SqlIdentifiers.quote(dialect, key) + " = source." + SqlIdentifiers.quote(dialect, key))
                    .toList());
            String updates = String.join(", ", columns.stream()
                    .filter(column -> !keys.contains(column))
                    .map(column -> "target." + SqlIdentifiers.quote(dialect, column) + " = source." + SqlIdentifiers.quote(dialect, column))
                    .toList());
            String sourceCols = String.join(", ", columns.stream().map(column -> "?").toList());
            sql = "MERGE INTO " + qualified + " AS target USING (VALUES (" + sourceCols + ")) AS source (" + columnSql + ") ON " + on
                    + (updates.isBlank() ? "" : " WHEN MATCHED THEN UPDATE SET " + updates)
                    + " WHEN NOT MATCHED THEN INSERT (" + columnSql + ") VALUES ("
                    + String.join(", ", columns.stream().map(column -> "source." + SqlIdentifiers.quote(dialect, column)).toList())
                    + ")";
        }
        return runUpdate(connection, sql, params, timeoutSec);
    }

    private StepResult delete(String dialect, Connection connection, JsonNode table, String qualified, int timeoutSec)
            throws SQLException {
        Where where = where(dialect, table.get("where"));
        if (where.params.isEmpty()) {
            throw new IllegalArgumentException("Delete requires a where clause");
        }
        String sql = "DELETE FROM " + qualified + where.sql;
        return runUpdate(connection, sql, where.params, timeoutSec);
    }

    private StepResult procedure(String dialect, Connection connection, JsonNode procedure, int timeoutSec)
            throws SQLException {
        if (procedure == null || procedure.isMissingNode() || procedure.isNull()) {
            throw new IllegalArgumentException("Stored procedure step requires a procedure object");
        }
        String qualified = SqlIdentifiers.qualify(dialect, textOrNull(procedure, "schema"), required(procedure, "name"));
        JsonNode parameters = procedure.path("parameters");
        int count = parameters.isArray() ? parameters.size() : 0;
        String placeholders = count == 0 ? "" : String.join(", ", java.util.Collections.nCopies(count, "?"));
        String sql = "snowflake".equals(dialect)
                ? "CALL " + qualified + "(" + placeholders + ")"
                : "{call " + qualified + "(" + placeholders + ")}";

        try (CallableStatement statement = connection.prepareCall(sql)) {
            statement.setQueryTimeout(timeoutSec);
            List<OutParam> outs = new ArrayList<>();
            if (parameters.isArray()) {
                for (int i = 0; i < parameters.size(); i++) {
                    JsonNode parameter = parameters.get(i);
                    int index = i + 1;
                    String mode = parameter.path("mode").asText("IN").toUpperCase(Locale.ROOT);
                    if (mode.contains("OUT")) {
                        int sqlType = sqlType(parameter.path("sqlType").asText("VARCHAR"));
                        statement.registerOutParameter(index, sqlType);
                        outs.add(new OutParam(index, parameter.path("name").asText("out" + index)));
                    }
                    if (mode.contains("IN") || "IN".equals(mode)) {
                        statement.setObject(index, jdbcValue(parameter.get("value")));
                    }
                }
            }
            boolean hasResult = statement.execute();
            ObjectNode output = mapper.createObjectNode();
            ArrayNode resultSets = output.putArray("resultSets");
            while (true) {
                if (hasResult) {
                    try (ResultSet rs = statement.getResultSet()) {
                        resultSets.add(readRows(rs));
                    }
                } else if (statement.getUpdateCount() == -1) {
                    break;
                }
                hasResult = statement.getMoreResults();
            }
            ObjectNode out = output.putObject("out");
            for (OutParam param : outs) {
                Object value = statement.getObject(param.index);
                out.set(param.name, mapper.valueToTree(value));
            }
            if (resultSets.size() == 1) {
                output.set("rows", resultSets.get(0));
            }
            return StepResult.ok(output);
        }
    }

    private StepResult query(Connection connection, JsonNode step, int timeoutSec, boolean expectRows) throws SQLException {
        String sql = required(step, "sql");
        if (sql.contains(";") || sql.contains("--") || sql.contains("/*") || sql.contains("*/") || sql.contains("#")) {
            throw new IllegalArgumentException("SQL comments and multiple statements are not allowed");
        }
        List<Object> params = new ArrayList<>();
        JsonNode paramNode = step.get("params");
        if (paramNode != null && paramNode.isArray()) {
            paramNode.forEach(item -> params.add(jdbcValue(item)));
        }
        return expectRows ? runQuery(connection, sql, params, timeoutSec) : runUpdate(connection, sql, params, timeoutSec);
    }

    private StepResult runQuery(Connection connection, String sql, List<Object> params, int timeoutSec) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(timeoutSec);
            bind(statement, params);
            try (ResultSet rs = statement.executeQuery()) {
                ObjectNode output = mapper.createObjectNode();
                ArrayNode rows = readRows(rs);
                output.set("rows", rows);
                output.put("rowCount", rows.size());
                return StepResult.ok(output);
            }
        }
    }

    private StepResult runUpdate(Connection connection, String sql, List<Object> params, int timeoutSec) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(timeoutSec);
            bind(statement, params);
            int updated = statement.executeUpdate();
            ObjectNode output = mapper.createObjectNode();
            output.put("updateCount", updated);
            return StepResult.ok(output);
        }
    }

    private ArrayNode readRows(ResultSet rs) throws SQLException {
        ArrayNode rows = mapper.createArrayNode();
        ResultSetMetaData meta = rs.getMetaData();
        int columns = meta.getColumnCount();
        int limit = 1000;
        while (rs.next() && rows.size() < limit) {
            ObjectNode row = mapper.createObjectNode();
            for (int i = 1; i <= columns; i++) {
                String label = meta.getColumnLabel(i);
                Object value = rs.getObject(i);
                row.set(label, mapper.valueToTree(value));
            }
            rows.add(row);
        }
        return rows;
    }

    private Where where(String dialect, JsonNode whereNode) {
        Where where = new Where();
        if (whereNode == null || whereNode.isNull() || whereNode.isMissingNode()) {
            where.sql = "";
            return where;
        }
        List<String> clauses = new ArrayList<>();
        if (whereNode.isObject()) {
            whereNode.fields().forEachRemaining(entry -> {
                clauses.add(SqlIdentifiers.quote(dialect, entry.getKey()) + " = ?");
                where.params.add(jdbcValue(entry.getValue()));
            });
        } else if (whereNode.isArray()) {
            for (JsonNode clause : whereNode) {
                String column = SqlIdentifiers.quote(dialect, required(clause, "column"));
                String op = clause.path("op").asText("=").toLowerCase(Locale.ROOT);
                switch (op) {
                    case "=", "eq" -> {
                        clauses.add(column + " = ?");
                        where.params.add(jdbcValue(clause.get("value")));
                    }
                    case "!=", "<>", "ne" -> {
                        clauses.add(column + " <> ?");
                        where.params.add(jdbcValue(clause.get("value")));
                    }
                    case ">", "gt" -> {
                        clauses.add(column + " > ?");
                        where.params.add(jdbcValue(clause.get("value")));
                    }
                    case "<", "lt" -> {
                        clauses.add(column + " < ?");
                        where.params.add(jdbcValue(clause.get("value")));
                    }
                    case ">=", "gte" -> {
                        clauses.add(column + " >= ?");
                        where.params.add(jdbcValue(clause.get("value")));
                    }
                    case "<=", "lte" -> {
                        clauses.add(column + " <= ?");
                        where.params.add(jdbcValue(clause.get("value")));
                    }
                    case "like" -> {
                        clauses.add(column + " LIKE ?");
                        where.params.add(jdbcValue(clause.get("value")));
                    }
                    case "in" -> {
                        JsonNode values = clause.get("value");
                        if (values == null || !values.isArray() || values.isEmpty()) {
                            throw new IllegalArgumentException("IN clause requires a non-empty value array");
                        }
                        List<String> marks = new ArrayList<>();
                        values.forEach(item -> {
                            marks.add("?");
                            where.params.add(jdbcValue(item));
                        });
                        clauses.add(column + " IN (" + String.join(", ", marks) + ")");
                    }
                    default -> throw new IllegalArgumentException("Unsupported where operator: " + op);
                }
            }
        } else {
            throw new IllegalArgumentException("where must be an object or array");
        }
        where.sql = clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses);
        return where;
    }

    public void evict(String connectionId) {
        if (connectionId == null || connectionId.isBlank()) {
            return;
        }
        PooledSource existing = pools.remove(connectionId);
        if (existing != null) {
            existing.dataSource.close();
        }
    }

    @PreDestroy
    void closePools() {
        pools.values().forEach(pool -> pool.dataSource.close());
        pools.clear();
    }

    private Connection open(String connectionId, String dialect, JsonNode config) throws SQLException {
        return pool(connectionId, dialect, config).getConnection();
    }

    private HikariDataSource pool(String connectionId, String dialect, JsonNode config) {
        String key = connectionId == null || connectionId.isBlank() ? dialect + "|" + config.toString() : connectionId;
        String fingerprint = dialect + "|" + config.toString();
        PooledSource existing = pools.get(key);
        if (existing != null && fingerprint.equals(existing.fingerprint) && !existing.dataSource.isClosed()) {
            return existing.dataSource;
        }
        synchronized (pools) {
            existing = pools.get(key);
            if (existing != null && fingerprint.equals(existing.fingerprint) && !existing.dataSource.isClosed()) {
                return existing.dataSource;
            }
            if (existing != null) {
                existing.dataSource.close();
            }
            HikariDataSource created = createPool(key, dialect, config);
            pools.put(key, new PooledSource(fingerprint, created));
            return created;
        }
    }

    private HikariDataSource createPool(String key, String dialect, JsonNode config) {
        Properties props = new Properties();
        String url = config.path("jdbcUrl").asText(null);
        if (url == null || url.isBlank()) {
            url = switch (dialect) {
                case "mysql" -> mysqlUrl(config);
                case "sqlserver" -> sqlServerUrl(config);
                case "snowflake" -> snowflakeUrl(config, props);
                case "h2" -> "jdbc:h2:mem:" + JdbcUrls.requireName(config.path("database").asText("chainline"), "database")
                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
                case "oracle" -> oracleUrl(config);
                default -> throw new IllegalArgumentException("Unsupported database kind: " + dialect);
            };
        }
        url = JdbcUrls.requireUrl(dialect, url);
        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("chainline-" + key);
        hikari.setJdbcUrl(url);
        if (config.hasNonNull("username")) {
            hikari.setUsername(config.path("username").asText());
        }
        if (config.hasNonNull("password")) {
            hikari.setPassword(config.path("password").asText());
        }
        props.forEach((name, value) -> hikari.addDataSourceProperty(String.valueOf(name), value));
        int poolSize = Math.max(1, config.path("poolSize").asInt(5));
        hikari.setMaximumPoolSize(poolSize);
        hikari.setMinimumIdle(Math.max(0, Math.min(poolSize, config.path("minimumIdle").asInt(1))));
        hikari.setConnectionTimeout(Math.max(250, config.path("timeoutMs").asInt(properties.getDefaultTimeoutMs())));
        hikari.setAutoCommit(true);
        return new HikariDataSource(hikari);
    }

    private record PooledSource(String fingerprint, HikariDataSource dataSource) {}

    private String mysqlUrl(JsonNode config) {
        String host = JdbcUrls.requireHost(required(config, "host"));
        int port = config.path("port").asInt(3306);
        String database = JdbcUrls.requireName(required(config, "database"), "database");
        boolean ssl = config.path("ssl").asBoolean(false);
        boolean allowPublicKeyRetrieval = config.path("allowPublicKeyRetrieval").asBoolean(false);
        return "jdbc:mysql://" + host + ":" + port + "/" + database
                + "?useSSL=" + ssl
                + "&allowPublicKeyRetrieval=" + allowPublicKeyRetrieval
                + "&connectTimeout=" + config.path("timeoutMs").asInt(properties.getDefaultTimeoutMs());
    }

    private String sqlServerUrl(JsonNode config) {
        String host = JdbcUrls.requireHost(required(config, "host"));
        int port = config.path("port").asInt(1433);
        String database = JdbcUrls.requireName(required(config, "database"), "database");
        boolean ssl = config.path("ssl").asBoolean(true);
        return "jdbc:sqlserver://" + host + ":" + port
                + ";databaseName=" + database
                + ";encrypt=" + ssl
                + ";trustServerCertificate=" + !ssl
                + ";loginTimeout=" + Math.max(1, config.path("timeoutMs").asInt(properties.getDefaultTimeoutMs()) / 1000);
    }

    private String snowflakeUrl(JsonNode config, Properties props) {
        String account = JdbcUrls.requireHost(required(config, "account"));
        String host = account.contains(".") ? account : account + ".snowflakecomputing.com";
        if (config.hasNonNull("warehouse")) {
            props.setProperty("warehouse", config.path("warehouse").asText());
        }
        if (config.hasNonNull("database")) {
            props.setProperty("db", config.path("database").asText());
        }
        if (config.hasNonNull("schema")) {
            props.setProperty("schema", config.path("schema").asText());
        }
        if (config.hasNonNull("role")) {
            props.setProperty("role", config.path("role").asText());
        }
        if (config.hasNonNull("authenticator")) {
            props.setProperty("authenticator", config.path("authenticator").asText());
        }
        if (config.hasNonNull("privateKey")) {
            props.setProperty("privateKey", config.path("privateKey").asText());
        }
        return "jdbc:snowflake://" + host + "/";
    }

    private String oracleUrl(JsonNode config) {
        String host = JdbcUrls.requireHost(required(config, "host"));
        int port = config.path("port").asInt(1521);
        if (config.hasNonNull("sid")) {
            String sid = JdbcUrls.requireName(config.path("sid").asText(), "sid");
            return "jdbc:oracle:thin:@" + host + ":" + port + ":" + sid;
        }
        String service = JdbcUrls.requireName(required(config, "service"), "service");
        return "jdbc:oracle:thin:@//" + host + ":" + port + "/" + service;
    }

    private String validationSql(String dialect) {
        return "oracle".equals(dialect) ? "SELECT 1 FROM DUAL" : "SELECT 1";
    }

    private String normalizeKind(String kind) {
        String value = kind == null ? "" : kind.toLowerCase(Locale.ROOT);
        return switch (value) {
            case "mysql" -> "mysql";
            case "sqlserver", "mssql", "sql_server" -> "sqlserver";
            case "snowflake" -> "snowflake";
            case "h2" -> "h2";
            case "oracle", "ora" -> "oracle";
            default -> throw new IllegalArgumentException("Unsupported database kind: " + kind);
        };
    }

    private void bind(PreparedStatement statement, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            statement.setObject(i + 1, params.get(i));
        }
    }

    private Object jdbcValue(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isNumber()) {
            return node.numberValue();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isTextual()) {
            return node.asText();
        }
        return node.toString();
    }

    private List<String> columns(JsonNode node) {
        List<String> columns = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> columns.add(SqlIdentifiers.require(item.asText(), "column")));
        }
        return columns;
    }

    private int sqlType(String name) {
        return switch (name.toUpperCase(Locale.ROOT)) {
            case "INTEGER", "INT" -> Types.INTEGER;
            case "BIGINT" -> Types.BIGINT;
            case "DECIMAL", "NUMERIC" -> Types.NUMERIC;
            case "BOOLEAN", "BIT" -> Types.BOOLEAN;
            case "DATE" -> Types.DATE;
            case "TIMESTAMP" -> Types.TIMESTAMP;
            default -> Types.VARCHAR;
        };
    }

    private String required(JsonNode node, String field) {
        String value = node.path(field).asText(null);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + field);
        }
        return value;
    }

    private String textOrNull(JsonNode node, String field) {
        String value = node.path(field).asText(null);
        return value == null || value.isBlank() ? null : value;
    }

    private static final class Where {
        private String sql = "";
        private final List<Object> params = new ArrayList<>();
    }

    private record OutParam(int index, String name) {}
}
