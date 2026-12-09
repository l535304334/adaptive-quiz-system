package app.quiz.practice;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** G3 JDBC sessions and fixture data. No production configuration is consulted. */
final class G3Database {
    static final String URL = "jdbc:mysql://127.0.0.1:3306/quiz_training_test";
    static final String PRACTICE_USER = "quiz_practice_g3";
    static final String AUTH_USER = "quiz_auth_g3";
    static final String FIXTURE_USER = "quiz_fixture_g3";
    static final String OBSERVER_USER = "quiz_readonly";
    static final String ACCOUNT_A = "g3_r01_a";
    static final String ACCOUNT_B = "g3_r01_b";

    private static final String PHASE_ONE = "g3-r01:phase1";
    private static final String PHASE_TWO = "g3-r01:phase2";
    private static final Map<String, String> PASSWORD_KEYS = Map.of(
            PRACTICE_USER, "QUIZ_G3_PRACTICE_PASSWORD", AUTH_USER, "QUIZ_G3_AUTH_PASSWORD",
            FIXTURE_USER, "QUIZ_G3_FIXTURE_PASSWORD", OBSERVER_USER, "QUIZ_G3_READONLY_PASSWORD");
    private static final Map<String, String> PROTECTED_ROLES = Map.of(
            "test_learner", "LEARNER", "admin_6a7b27ec80f94f7e", "ADMIN", "g2http_12da190046c0e056", "LEARNER");

    private static final Map<String, String> COLUMNS = Map.of(
            "users", "id,account_code,role,status,created_at,updated_at",
            "knowledge_points", "id,code,name,sort_order,enabled,created_at,updated_at",
            "questions", "id,code,knowledge_point_id,question_type,difficulty,stem,options_json,answer_keys_json,"
                    + "explanation,review_status,source_ref,review_ref,revision,created_at,updated_at",
            "practice_sessions", "id,user_id,mode,scope_json,target_count,completed_count,status,started_at,"
                    + "ended_at,end_reason,version,active_user_id",
            "session_items", "id,session_id,question_id,knowledge_point_id,sequence_no,status,question_revision,"
                    + "public_snapshot,grading_snapshot,context_snapshot,recommendation_snapshot,issued_at,"
                    + "resolved_at,issued_session_id",
            "answer_attempts", "id,item_id,selected_keys_json,is_correct,outcome_y,challenge_c,reward_r,"
                    + "scoring_version,reward_version,model_version_before,model_version_after,submitted_at",
            "linucb_model_states", "id,user_id,knowledge_point_id,feature_version,policy_version,a_matrix_json,"
                    + "b_vector_json,effective_updates,version,created_at,updated_at",
            "command_idempotency", "id,user_id,command_type,idempotency_key,HEX(request_fingerprint) AS request_fingerprint,"
                    + "fingerprint_version,http_status,response_body_json,resource_id,completed_at");

    private static final Map<String, Map<String, String>> OBJECT_GRANTS = Map.of(
            PRACTICE_USER, Map.of(
                    "users", "SELECT(id,role,status),UPDATE(id)",
                    "knowledge_points", "SELECT(id,code,enabled)",
                    "questions", "SELECT(id,code,knowledge_point_id,question_type,difficulty,revision,review_status,"
                            + "stem,options_json,answer_keys_json,explanation)",
                    "practice_sessions", "SELECT,INSERT(user_id,mode,scope_json,target_count,started_at),"
                            + "UPDATE(status,completed_count,end_reason,ended_at,version)",
                    "session_items", "SELECT,INSERT(session_id,question_id,knowledge_point_id,sequence_no,"
                            + "question_revision,public_snapshot,grading_snapshot,context_snapshot,recommendation_snapshot,issued_at),"
                            + "UPDATE(status,resolved_at)",
                    "answer_attempts", "SELECT(id,item_id,is_correct,submitted_at),INSERT(item_id,selected_keys_json,"
                            + "is_correct,outcome_y,challenge_c,reward_r,scoring_version,reward_version,model_version_before,"
                            + "model_version_after,submitted_at)",
                    "linucb_model_states", "SELECT(user_id,knowledge_point_id,version,effective_updates,feature_version,"
                            + "policy_version,a_matrix_json,b_vector_json),INSERT(user_id,knowledge_point_id,feature_version,"
                            + "policy_version,a_matrix_json,b_vector_json,effective_updates,version,created_at,updated_at),"
                            + "UPDATE(a_matrix_json,b_vector_json,effective_updates,version,updated_at)",
                    "command_idempotency", "SELECT(user_id,command_type,idempotency_key,request_fingerprint,"
                            + "fingerprint_version,http_status,response_body_json,resource_id),INSERT(user_id,command_type,"
                            + "idempotency_key,request_fingerprint,fingerprint_version,http_status,response_body_json,"
                            + "resource_id,completed_at)"),
            AUTH_USER, Map.of("users", "SELECT(id,account_code,password_hash,role,status),"
                    + "INSERT(account_code,password_hash,role,status,created_at,updated_at)"),
            FIXTURE_USER, Map.of(
                    "knowledge_points", "SELECT(id,code,sort_order),INSERT(code,name,sort_order,enabled,created_at,updated_at)",
                    "questions", "SELECT(id,code,knowledge_point_id),INSERT(code,knowledge_point_id,question_type,difficulty,"
                            + "stem,options_json,answer_keys_json,explanation,review_status,source_ref,review_ref,revision,"
                            + "created_at,updated_at)"),
            OBSERVER_USER, Map.of("*", "SELECT"));
    private static final Pattern PRIVILEGE = Pattern.compile("([A-Z]+)(?:\\(([a-z_,]+)\\))?");
    private static final Pattern GRANT = Pattern.compile("GRANT (.+) ON ([a-z_*.]+) TO ([a-z_0-9]+@127\\.0\\.0\\.1)");

    private static final List<Question> QUESTIONS = List.of(
            new Question("e", "EASY", "SINGLE", "[\"A\"]", """
                    [{"key":"A","text":"Synthetic A"},{"key":"B","text":"Synthetic B"}]
                    """),
            new Question("m", "MEDIUM", "MULTIPLE", "[\"A\",\"C\"]", """
                    [{"key":"A","text":"Synthetic A"},{"key":"B","text":"Synthetic B"},{"key":"C","text":"Synthetic C"}]
                    """),
            new Question("h", "HARD", "TRUE_FALSE", "true", """
                    [{"key":"true","text":"True"},{"key":"false","text":"False"}]
                    """));

    private final Map<String, String> passwords;
    private final boolean phaseOne;

    G3Database(Map<String, String> env) {
        String approval = env.get("QUIZ_G3_WRITE_APPROVAL");
        if (!PHASE_ONE.equals(approval) && !PHASE_TWO.equals(approval)) {
            throw new IllegalStateException("G3 JDBC requires matching explicit write approval");
        }
        phaseOne = PHASE_ONE.equals(approval);
        var values = new LinkedHashMap<String, String>();
        PASSWORD_KEYS.forEach((user, key) -> {
            String value = env.get(key);
            if (value == null || value.isBlank()) {
                throw new IllegalStateException("Missing G3 configuration: " + key);
            }
            values.put(user, value);
        });
        passwords = Map.copyOf(values);
    }

    Connection practice() throws SQLException {
        return connect(PRACTICE_USER);
    }

    Connection practice(G3JdbcTrace trace) throws SQLException {
        return connect(PRACTICE_USER, trace);
    }

    Connection fixture() throws SQLException {
        return connect(FIXTURE_USER);
    }

    Connection observer() throws SQLException {
        return connect(OBSERVER_USER);
    }

    Connection observer(G3JdbcTrace trace) throws SQLException {
        return connect(OBSERVER_USER, trace);
    }

    void preflight() throws SQLException {
        for (String user : List.of(PRACTICE_USER, AUTH_USER, FIXTURE_USER, OBSERVER_USER)) {
            try (Connection connection = connect(user); Statement sql = connection.createStatement()) {
                verifyGrants(sql, user);
                try (ResultSet row = sql.executeQuery("""
                        SELECT @@global.innodb_deadlock_detect, @@global.innodb_rollback_on_timeout,
                               @@session.transaction_isolation, @@session.innodb_lock_wait_timeout,
                               @@session.lock_wait_timeout
                        """)) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getInt(1)).as("InnoDB deadlock detection").isEqualTo(1);
                    assertThat(row.getInt(2)).as("InnoDB timeout leaves explicit rollback to application").isZero();
                    assertThat(row.getString(3)).as("initial G3 isolation").isEqualTo("REPEATABLE-READ");
                    if (PRACTICE_USER.equals(user)) {
                        assertThat(row.getInt(4)).as("practice row lock wait seconds").isEqualTo(1);
                        assertThat(row.getInt(5)).as("practice metadata lock wait seconds").isEqualTo(1);
                    }
                }
            }
        }
    }

    Snapshot snapshot() throws SQLException {
        try (Connection connection = observer(); Statement sql = connection.createStatement()) {
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            try {
                Map<String, String> schema = schema(sql);
                verifyObservationScope(sql);
                Map<String, List<Map<String, String>>> tables = new TreeMap<>();
                for (var table : COLUMNS.entrySet()) {
                    tables.put(table.getKey(), queryRows(sql, "SELECT " + table.getValue()
                            + " FROM " + table.getKey() + " ORDER BY id"));
                }
                return new Snapshot(Map.copyOf(tables), schema);
            } finally {
                connection.rollback();
            }
        }
    }

    static void verifyFresh(Snapshot snapshot) {
        verifyProtected(snapshot);
        assertThat(snapshot.rows("users")).as("exactly the three previously recorded G2 accounts").hasSize(3);
        snapshot.counts().forEach((table, count) -> {
            if (!"users".equals(table)) {
                assertThat(count).as("fresh G3 rows in %s", table).isZero();
            }
        });
    }

    static void verifyProtected(Snapshot snapshot) {
        var accounts = snapshot.protectedAccounts();
        assertThat(accounts.keySet()).as("G2 protected accounts").isEqualTo(PROTECTED_ROLES.keySet());
        accounts.forEach((account, row) -> {
            assertThat(Long.parseLong(row.get("id"))).as("protected account ID").isPositive();
            assertThat(row.get("role")).as("protected role for %s", account).isEqualTo(PROTECTED_ROLES.get(account));
            assertThat(row.get("status")).as("protected status for %s", account).isEqualTo("ENABLED");
        });
    }

    void loadQuestions() throws SQLException {
        if (!phaseOne) {
            throw new IllegalStateException("G3 fixture insert requires phase1 approval");
        }
        try (Connection connection = fixture(); Statement read = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                assertThat(queryRows(read, "SELECT id,code,sort_order FROM knowledge_points")).isEmpty();
                assertThat(queryRows(read, "SELECT id,code,knowledge_point_id FROM questions")).isEmpty();
                var chapters = new TreeMap<String, Long>();
                var questionChapters = new TreeMap<String, Long>();
                for (int order = 1; order <= 2; order++) {
                    String chapterCode = "DS0" + order;
                    long chapterId = insertChapter(connection, chapterCode, order);
                    chapters.put(chapterCode, chapterId);
                    for (Question question : QUESTIONS) {
                        String code = "g3_r01_ds0" + order + "_" + question.suffix();
                        insertQuestion(connection, chapterId, code, question);
                        questionChapters.put(code, chapterId);
                    }
                }
                assertThat(longByCode(read, "SELECT code,id AS value FROM knowledge_points")).isEqualTo(chapters);
                assertThat(longByCode(read, "SELECT code,sort_order AS value FROM knowledge_points"))
                        .isEqualTo(Map.of("DS01", 1L, "DS02", 2L));
                assertThat(longByCode(read, "SELECT code,knowledge_point_id AS value FROM questions"))
                        .isEqualTo(questionChapters);
                connection.commit();
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        }
    }

    private Connection connect(String user) throws SQLException {
        return connect(user, null);
    }

    private Connection connect(String user, G3JdbcTrace trace) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", passwords.get(user));
        properties.setProperty("createDatabaseIfNotExist", "false");
        properties.setProperty("autoReconnect", "false");
        properties.setProperty("connectionTimeZone", "+00:00");
        properties.setProperty("forceConnectionTimeZoneToSession", "true");
        String timeout = PRACTICE_USER.equals(user) ? "1000" : "5000";
        properties.setProperty("connectTimeout", timeout);
        properties.setProperty("socketTimeout", timeout);
        if (PRACTICE_USER.equals(user)) {
            properties.setProperty("sessionVariables", "innodb_lock_wait_timeout=1,lock_wait_timeout=1");
        }
        Connection connection = null;
        try {
            if (trace == null) {
                connection = DriverManager.getConnection(URL, properties);
                verifySession(connection, user);
            } else {
                var opened = trace.jdbcStage("jdbc-connect", null, null,
                        () -> DriverManager.getConnection(URL, properties));
                connection = opened;
                trace.jdbcStage("jdbc-session-check", opened, null, () -> verifySession(opened, user));
            }
            return connection;
        } catch (SQLException failure) {
            var sanitized = new SQLException("G3 JDBC session validation failed for " + user,
                    failure.getSQLState(), failure.getErrorCode());
            closeAfterFailure(connection, sanitized);
            throw sanitized;
        } catch (RuntimeException | Error failure) {
            closeAfterFailure(connection, failure);
            throw failure;
        }
    }

    private static Connection verifySession(Connection connection, String user) throws SQLException {
        if (OBSERVER_USER.equals(user)) {
            connection.setReadOnly(true);
        }
        try (Statement sql = connection.createStatement(); ResultSet row = sql.executeQuery("""
                SELECT VERSION(), DATABASE(), CURRENT_USER(), CURRENT_ROLE(), @@session.time_zone,
                       @@session.character_set_connection, @@session.foreign_key_checks
                """)) {
            assertThat(row.next()).isTrue();
            assertThat(row.getString(1)).matches("8\\.0\\.42(?:-commercial)?");
            assertThat(row.getString(2)).isEqualTo("quiz_training_test");
            assertThat(row.getString(3)).isEqualTo(user + "@127.0.0.1");
            assertThat(row.getString(4)).isEqualTo("NONE");
            assertThat(row.getString(5)).isIn("+00:00", "UTC");
            assertThat(row.getString(6)).isEqualTo("utf8mb4");
            assertThat(row.getInt(7)).as("session foreign key checks").isEqualTo(1);
        }
        return connection;
    }

    private static void closeAfterFailure(Connection connection, Throwable failure) {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(new SQLException("G3 JDBC close failed",
                        closeFailure.getSQLState(), closeFailure.getErrorCode()));
            }
        }
    }

    private static void verifyGrants(Statement sql, String user) throws SQLException {
        Map<String, Map<String, Set<String>>> expected = new TreeMap<>();
        expected.put("*.*", Map.of("USAGE", Set.of()));
        OBJECT_GRANTS.get(user).forEach((table, rights) ->
                expected.put("quiz_training_test." + table, privileges(rights)));
        Map<String, Map<String, Set<String>>> actual = new TreeMap<>();
        try (var rows = sql.executeQuery("SHOW GRANTS")) {
            while (rows.next()) {
                var grant = GRANT.matcher(rows.getString(1).replace("`", "").replace("'", "")
                        .replace("\\_", "_"));
                assertThat(grant.matches()).as("recognized grant form for %s", user).isTrue();
                assertThat(grant.group(3)).isEqualTo(user + "@127.0.0.1");
                assertThat(actual.put(grant.group(2), privileges(grant.group(1))))
                        .as("one grant per object for %s", user).isNull();
            }
        }
        assertThat(actual).as("exact G3 grants for %s", user).isEqualTo(expected);
    }

    static Map<String, Set<String>> privileges(String expression) {
        var result = new TreeMap<String, Set<String>>();
        for (String term : expression.replace(" ", "").split(",(?=[A-Z])")) {
            var match = PRIVILEGE.matcher(term);
            assertThat(match.matches()).as("recognized G3 privilege form").isTrue();
            Set<String> columns = match.group(2) == null ? Set.of() : Set.of(match.group(2).split(","));
            assertThat(result.put(match.group(1), columns)).as("one entry per privilege").isNull();
        }
        return result;
    }

    private static Map<String, String> schema(Statement sql) throws SQLException {
        List<Map<String, String>> tables = queryRows(sql, """
                SELECT TABLE_NAME AS name, ENGINE AS engine, TABLE_COLLATION AS collation_name
                FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
                """);
        Set<String> tableNames = new HashSet<>();
        for (var table : tables) {
            tableNames.add(table.get("name"));
            assertThat(table.get("engine")).isEqualTo("InnoDB");
            assertThat(table.get("collation_name")).isEqualTo("utf8mb4_0900_bin");
        }
        assertThat(tableNames).as("V1 table names").isEqualTo(COLUMNS.keySet());
        try (var row = sql.executeQuery("""
                SELECT
                  (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()),
                  (SELECT COUNT(*) FROM (SELECT DISTINCT TABLE_NAME,INDEX_NAME
                    FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()) AS v1_index_names),
                  (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
                    WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_TYPE='CHECK' AND ENFORCED='YES'),
                  (SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA=DATABASE() AND EXTRA='STORED GENERATED')
                """)) {
            assertThat(row.next()).isTrue();
            assertThat(List.of(row.getInt(1), row.getInt(2), row.getInt(3), row.getInt(4)))
                    .as("G2 schema totals: columns, indexes, enforced checks, stored generators")
                    .containsExactly(88, 26, 29, 2);
        }
        var foreignKeys = queryRows(sql, """
                SELECT CONSTRAINT_NAME AS name, UPDATE_RULE AS update_rule, DELETE_RULE AS delete_rule
                FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE()
                """);
        assertThat(foreignKeys).extracting(row -> row.get("name")).containsExactlyInAnyOrder("fk_questions_kp",
                "fk_sessions_user", "fk_items_session", "fk_items_question", "fk_items_kp", "fk_attempts_item",
                "fk_models_user", "fk_models_kp", "fk_commands_user");
        for (var foreignKey : foreignKeys) {
            assertThat(foreignKey.get("update_rule")).isEqualTo("RESTRICT");
            assertThat(foreignKey.get("delete_rule")).isEqualTo("RESTRICT");
        }
        var uniqueIndexes = queryRows(sql, """
                SELECT INDEX_NAME AS name, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS indexed_columns
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA=DATABASE() AND NON_UNIQUE=0 AND INDEX_NAME<>'PRIMARY'
                GROUP BY TABLE_NAME, INDEX_NAME
                """);
        var uniqueKeys = new TreeMap<String, String>();
        for (var index : uniqueIndexes) {
            uniqueKeys.put(index.get("name"), index.get("indexed_columns"));
        }
        assertThat(uniqueKeys).as("V1 unique keys").isEqualTo(Map.ofEntries(
                Map.entry("uq_users_account", "account_code"), Map.entry("uq_kp_code", "code"),
                Map.entry("uq_kp_order", "sort_order"), Map.entry("uq_questions_code", "code"),
                Map.entry("uq_session_active", "active_user_id"), Map.entry("uq_item_issued", "issued_session_id"),
                Map.entry("uq_item_question", "session_id,question_id"), Map.entry("uq_item_sequence", "session_id,sequence_no"),
                Map.entry("uq_attempt_item", "item_id"), Map.entry("uq_model_user_chapter", "user_id,knowledge_point_id"),
                Map.entry("uq_command_scope", "user_id,command_type,idempotency_key")));
        var digests = new TreeMap<String, String>();
        for (String table : COLUMNS.keySet()) {
            try (ResultSet row = sql.executeQuery("SHOW CREATE TABLE " + table)) {
                assertThat(row.next()).isTrue();
                String definition = row.getString(2).replaceFirst("(?m)(ENGINE=InnoDB) AUTO_INCREMENT=[0-9]+", "$1");
                digests.put(table, sha256(definition));
            }
        }
        return Map.copyOf(digests);
    }

    private static String sha256(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void verifyObservationScope(Statement sql) throws SQLException {
        try (ResultSet row = sql.executeQuery("""
                SELECT NOT EXISTS (SELECT 1 FROM users WHERE account_code NOT IN
                    ('test_learner','admin_6a7b27ec80f94f7e','g2http_12da190046c0e056','g3_r01_a','g3_r01_b'))
                    AND NOT EXISTS (SELECT 1 FROM knowledge_points WHERE code NOT IN ('DS01','DS02'))
                    AND NOT EXISTS (SELECT 1 FROM questions WHERE code NOT IN
                        ('g3_r01_ds01_e','g3_r01_ds01_m','g3_r01_ds01_h',
                         'g3_r01_ds02_e','g3_r01_ds02_m','g3_r01_ds02_h')
                        OR knowledge_point_id NOT IN (SELECT id FROM knowledge_points))
                    AND NOT EXISTS (SELECT 1 FROM practice_sessions WHERE user_id NOT IN
                        (SELECT id FROM users WHERE account_code IN ('g3_r01_a','g3_r01_b')))
                    AND NOT EXISTS (SELECT 1 FROM session_items WHERE session_id NOT IN (SELECT id FROM practice_sessions)
                        OR question_id NOT IN (SELECT id FROM questions)
                        OR knowledge_point_id NOT IN (SELECT id FROM knowledge_points))
                    AND NOT EXISTS (SELECT 1 FROM answer_attempts WHERE item_id NOT IN (SELECT id FROM session_items))
                    AND NOT EXISTS (SELECT 1 FROM linucb_model_states WHERE user_id NOT IN
                        (SELECT id FROM users WHERE account_code IN ('g3_r01_a','g3_r01_b'))
                        OR knowledge_point_id NOT IN (SELECT id FROM knowledge_points))
                    AND NOT EXISTS (SELECT 1 FROM command_idempotency WHERE LEFT(idempotency_key,7)<>'g3-r01-'
                        OR user_id NOT IN (SELECT id FROM users WHERE account_code IN ('g3_r01_a','g3_r01_b')))
                """)) {
            assertThat(row.next()).isTrue();
            assertThat(row.getBoolean(1)).as("all rows belong to the protected G2 set or the G3 run").isTrue();
        }
    }

    private static List<Map<String, String>> queryRows(Statement sql, String query) throws SQLException {
        var result = new ArrayList<Map<String, String>>();
        try (ResultSet rows = sql.executeQuery(query)) {
            var metadata = rows.getMetaData();
            while (rows.next()) {
                var row = new LinkedHashMap<String, String>();
                for (int column = 1; column <= metadata.getColumnCount(); column++) {
                    row.put(metadata.getColumnLabel(column), rows.getString(column));
                }
                result.add(Collections.unmodifiableMap(row));
            }
        }
        return List.copyOf(result);
    }

    private static Map<String, Long> longByCode(Statement sql, String query) throws SQLException {
        var result = new TreeMap<String, Long>();
        for (var row : queryRows(sql, query)) {
            assertThat(result.put(row.get("code"), Long.parseLong(row.get("value")))).isNull();
        }
        return result;
    }

    private static long insertChapter(Connection connection, String code, int order) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO knowledge_points (code,name,sort_order,enabled,created_at,updated_at)
                VALUES (?,?,?,1,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, Statement.RETURN_GENERATED_KEYS)) {
            insert.setString(1, code);
            insert.setString(2, "G3 synthetic fixture " + code);
            insert.setInt(3, order);
            return insertAndGetId(insert);
        }
    }

    private static void insertQuestion(Connection connection, long chapterId, String code, Question question)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO questions (code,knowledge_point_id,question_type,difficulty,stem,options_json,answer_keys_json,
                    explanation,review_status,source_ref,review_ref,revision,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,'APPROVED','g3-r01-synthetic','g3-r01-review',1,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, Statement.RETURN_GENERATED_KEYS)) {
            insert.setString(1, code);
            insert.setLong(2, chapterId);
            insert.setString(3, question.type());
            insert.setString(4, question.difficulty());
            insert.setString(5, "G3 synthetic question " + code);
            insert.setString(6, question.options());
            insert.setString(7, question.answer());
            insert.setString(8, "G3 synthetic explanation " + code);
            insertAndGetId(insert);
        }
    }

    private static long insertAndGetId(PreparedStatement insert) throws SQLException {
        assertThat(insert.executeUpdate()).isEqualTo(1);
        try (var keys = insert.getGeneratedKeys()) {
            assertThat(keys.next()).as("G3 generated fixture ID").isTrue();
            long id = keys.getLong(1);
            assertThat(id).isPositive();
            return id;
        }
    }

    record Snapshot(Map<String, List<Map<String, String>>> tables, Map<String, String> schema) {
        List<Map<String, String>> rows(String table) {
            return tables.get(table);
        }

        Map<String, Integer> counts() {
            var counts = new TreeMap<String, Integer>();
            tables.forEach((table, rows) -> counts.put(table, rows.size()));
            return Map.copyOf(counts);
        }

        Map<String, Map<String, String>> protectedAccounts() {
            var accounts = new TreeMap<String, Map<String, String>>();
            for (var row : rows("users")) {
                if (PROTECTED_ROLES.containsKey(row.get("account_code"))) {
                    accounts.put(row.get("account_code"), row);
                }
            }
            return Map.copyOf(accounts);
        }
    }

    private record Question(String suffix, String difficulty, String type, String answer, String options) {}
}
