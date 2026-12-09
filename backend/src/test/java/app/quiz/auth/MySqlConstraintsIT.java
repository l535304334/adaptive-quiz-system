package app.quiz.auth;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Opt-in G2-D acceptance. All fixture writes use one rollback-only connection. */
class MySqlConstraintsIT {
    private static final List<String> TABLES = List.of("users", "knowledge_points", "questions",
            "practice_sessions", "session_items", "answer_attempts", "linucb_model_states", "command_idempotency");

    @Test
    void constraintsRejectInvalidFixtureWritesAndRollbackPreservesRows() throws SQLException {
        String url = System.getenv("QUIZ_AUTH_DB_URL");
        String account = System.getenv("QUIZ_AUTH_DB_USER");
        assertThat("true".equals(System.getenv("QUIZ_G2_CONSTRAINT_WRITES_ALLOWED"))
                && "jdbc:mysql://127.0.0.1:3306/quiz_training_test".equals(url)
                && "quiz_g2_writer".equals(account)).as("explicit G2-D opt-in and local test target").isTrue();

        try (Connection connection = MySqlAccounts.dataSource(url, account, System.getenv("QUIZ_AUTH_DB_PASSWORD")).getConnection();
             Statement sql = connection.createStatement()) {
            assertThat(scalar(sql, """
                    SELECT DATABASE()='quiz_training_test' AND CURRENT_USER()='quiz_g2_writer@127.0.0.1'
                      AND CURRENT_ROLE()='NONE' AND @@session.foreign_key_checks=1
                      AND @@session.time_zone IN ('+00:00','UTC')
                      AND @@session.character_set_connection='utf8mb4'
                    """)).as("identity, target and constraint settings").isEqualTo(1);
            assertThat(scalar(sql, """
                    SELECT COUNT(*) FROM information_schema.TABLES
                    WHERE TABLE_SCHEMA=DATABASE() AND ENGINE='InnoDB'
                    """)).isEqualTo(8);
            assertThat(scalar(sql, "SELECT COUNT(*) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=DATABASE()"))
                    .as("no fixture side effects through visible triggers").isZero();
            connection.setAutoCommit(false);
            List<Long> before = counts(sql);
            List<String> usersBefore = users(sql);
            assertThat(before).as("G2-C rows only, with other fixture tables empty")
                    .containsExactly(2L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
            String tag = "g2d_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            Throwable failure = null;
            try {
                runCases(sql, tag);
            } catch (SQLException | RuntimeException | AssertionError problem) {
                failure = problem;
                throw problem;
            } finally {
                try {
                    connection.rollback();
                    assertThat(counts(sql)).as("committed counts after rollback").isEqualTo(before);
                    assertThat(users(sql)).as("preserved G2-C identities, roles and statuses").isEqualTo(usersBefore);
                } catch (SQLException | RuntimeException | AssertionError rollbackFailure) {
                    if (failure == null) {
                        throw rollbackFailure;
                    }
                    failure.addSuppressed(rollbackFailure);
                } finally {
                    connection.rollback();
                }
            }
        }
    }

    private static void runCases(Statement sql, String tag) throws SQLException {
        // Explicit, checked surrounding fixture values allow each negative to target one constraint.
        long base = -1_000_000_000L - java.util.concurrent.ThreadLocalRandom.current().nextInt(1_000_000_000);
        for (String table : TABLES) {
            assertThat(scalar(sql, "SELECT COUNT(*) FROM " + table + " WHERE id BETWEEN " + (base - 20) + " AND " + base))
                    .as("reserved fixture range in %s", table).isZero();
        }
        Row user = new Row("users", "id,account_code,password_hash,role,status,created_at,updated_at",
                base, "'" + tag + "'", "'g2d_fixture_disabled'", "'LEARNER'", "'DISABLED'", "UTC_TIMESTAMP(6)", "UTC_TIMESTAMP(6)");
        Row kp = new Row("knowledge_points", "id,code,name,sort_order,enabled,created_at,updated_at",
                base, "'" + tag + "'", "'G2-D fixture'", scalar(sql, "SELECT COALESCE(MAX(sort_order),0)+1 FROM knowledge_points"),
                1, "UTC_TIMESTAMP(6)", "UTC_TIMESTAMP(6)");
        Row question = new Row("questions", "id,code,knowledge_point_id,question_type,difficulty,stem,options_json,answer_keys_json,explanation,review_status,source_ref,review_ref,revision,created_at,updated_at",
                base, "'" + tag + "'", base, "'SINGLE'", "'EASY'", "'fixture'", "'[]'", "'[]'", "'fixture'", "'APPROVED'",
                "'fixture'", "'fixture'", 1, "UTC_TIMESTAMP(6)", "UTC_TIMESTAMP(6)");
        String now = "'2026-01-01 00:00:00.000000'";
        Row session = new Row("practice_sessions", "id,user_id,mode,scope_json,target_count,completed_count,status,started_at,ended_at,end_reason,version",
                base, base, "'SMART'", "'{}'", 1, 0, "'ACTIVE'", now, "NULL", "NULL", 0);
        Row item = new Row("session_items", "id,session_id,question_id,knowledge_point_id,sequence_no,status,question_revision,public_snapshot,grading_snapshot,context_snapshot,recommendation_snapshot,issued_at,resolved_at",
                base, base, base, base, 1, "'ISSUED'", 1, "'{}'", "'{}'", "'{}'", "'{}'", now, "NULL");
        Row attempt = new Row("answer_attempts", "id,item_id,selected_keys_json,is_correct,outcome_y,challenge_c,reward_r,scoring_version,reward_version,model_version_before,model_version_after,submitted_at",
                base, base, "'[]'", 1, 1, 0.5, 0.5, "'fixture'", "'fixture'", 0, 1, now);
        Row model = new Row("linucb_model_states", "id,user_id,knowledge_point_id,feature_version,policy_version,a_matrix_json,b_vector_json,effective_updates,version,created_at,updated_at",
                base, base, base, "'fixture'", "'fixture'", "'[]'", "'[]'", 0, 0, now, now);
        Row command = new Row("command_idempotency", "id,user_id,command_type,idempotency_key,request_fingerprint,fingerprint_version,http_status,response_body_json,resource_id,completed_at",
                base, base, "'START'", "'" + tag + "'", "UNHEX(REPEAT('00',32))", "'fixture'", 200, "'{}'", 1, now);

        insert(sql, user, kp, question, session, item, attempt, model, command);
        assertThat(scalar(sql, "SELECT COUNT(*) FROM practice_sessions WHERE id=" + base + " AND active_user_id=" + base)).isEqualTo(1);
        assertThat(scalar(sql, "SELECT COUNT(*) FROM session_items WHERE id=" + base + " AND issued_session_id=" + base)).isEqualTo(1);

        Row user2 = user.with("id", base - 1, "account_code", "'" + tag + "_2'");
        Row kp2 = kp.with("id", base - 1, "code", "'" + tag + "_2'", "sort_order", Long.parseLong(kp.value("sort_order")) + 1);
        Row question2 = question.with("id", base - 1, "code", "'" + tag + "_2'");
        Row session2 = session.with("id", base - 1, "status", "'FINISHED'", "ended_at", now, "end_reason", "'USER_REQUEST'");
        Row item2 = item.with("id", base - 1, "question_id", base - 1, "sequence_no", 2, "status", "'SKIPPED'", "resolved_at", now);

        checks(sql, user2, Map.of("ck_users_account", user2.with("account_code", "'INVALID'"),
                "ck_users_role", user2.with("role", "'INVALID'"), "ck_users_status", user2.with("status", "'INVALID'")));
        checks(sql, kp2, Map.of("ck_kp_sort_order", kp2.with("sort_order", 0), "ck_kp_enabled", kp2.with("enabled", 2)));
        checks(sql, question2, Map.of("ck_questions_type", question2.with("question_type", "'INVALID'"),
                "ck_questions_difficulty", question2.with("difficulty", "'INVALID'"), "ck_questions_review_status", question2.with("review_status", "'INVALID'"),
                "ck_questions_revision", question2.with("revision", 0), "ck_questions_review_fields", question2.with("review_ref", "' '")));
        checks(sql, session2, Map.of("ck_sessions_mode", session2.with("mode", "'INVALID'"),
                "ck_sessions_status", session2.with("status", "'INVALID'", "end_reason", "NULL"),
                "ck_sessions_counts", session2.with("target_count", 0), "ck_sessions_end_time", session2.with("ended_at", "NULL"),
                "ck_sessions_end_reason", session2.with("end_reason", "'TARGET_REACHED'"), "ck_sessions_version", session2.with("version", -1)));
        insert(sql, question2);
        checks(sql, item2, Map.of("ck_items_sequence", item2.with("sequence_no", 0),
                "ck_items_status", item2.with("status", "'INVALID'"), "ck_items_revision", item2.with("question_revision", 0),
                "ck_items_resolved_time", item2.with("resolved_at", "NULL")));
        insert(sql, item2);
        Row attempt2 = attempt.with("id", base - 1, "item_id", base - 1);
        checks(sql, attempt2, Map.of("ck_attempts_outcome", attempt2.with("is_correct", 0),
                "ck_attempts_challenge", attempt2.with("challenge_c", 2), "ck_attempts_reward", attempt2.with("reward_r", -1),
                "ck_attempts_model_versions", attempt2.with("model_version_after", 2)));
        insert(sql, kp2);
        Row model2 = model.with("id", base - 1, "knowledge_point_id", base - 1);
        checks(sql, model2, Map.of("ck_models_counters", model2.with("effective_updates", -1)));
        Row command2 = command.with("id", base - 1, "idempotency_key", "'" + tag + "_2'");
        checks(sql, command2, Map.of("ck_commands_type", command2.with("command_type", "'INVALID'"),
                "ck_commands_key", command2.with("idempotency_key", "'bad key'"), "ck_commands_status", command2.with("http_status", 500),
                "ck_commands_resource", command2.with("resource_id", 0)));

        Row question3 = question.with("id", base - 2, "code", "'" + tag + "_3'");
        insert(sql, question3);
        rejected(sql, session.with("id", base - 2).insert(), 1062, "uq_session_active");
        rejected(sql, item2.with("id", base - 2, "status", "'ISSUED'", "resolved_at", "NULL", "sequence_no", 3,
                "question_id", base - 2).insert(), 1062, "uq_item_issued");
        rejected(sql, item2.with("id", base - 2, "question_id", base, "sequence_no", 3).insert(), 1062, "uq_item_question");
        rejected(sql, item2.with("id", base - 2, "question_id", base - 2, "sequence_no", 1).insert(), 1062, "uq_item_sequence");
        rejected(sql, attempt.with("id", base - 2).insert(), 1062, "uq_attempt_item");
        insert(sql, session2, session2.with("id", base - 2));
        assertThat(scalar(sql, "SELECT COUNT(*) FROM practice_sessions WHERE id IN (" + (base - 1) + "," + (base - 2)
                + ") AND active_user_id IS NULL")).isEqualTo(2);
        Row item3 = item2.with("id", base - 2, "question_id", base - 2, "sequence_no", 3);
        insert(sql, item3);
        assertThat(scalar(sql, "SELECT COUNT(*) FROM session_items WHERE id IN (" + (base - 1) + "," + (base - 2)
                + ") AND issued_session_id IS NULL")).isEqualTo(2);

        long missing = base - 20;
        Row newItem = item2.with("id", base - 3, "session_id", base - 1, "sequence_no", 4);
        rejected(sql, question3.with("id", base - 3, "code", "'" + tag + "_4'", "knowledge_point_id", missing).insert(), 1452, "fk_questions_kp");
        rejected(sql, session2.with("id", base - 3, "user_id", missing).insert(), 1452, "fk_sessions_user");
        rejected(sql, newItem.with("session_id", missing).insert(), 1452, "fk_items_session");
        rejected(sql, newItem.with("question_id", missing).insert(), 1452, "fk_items_question");
        rejected(sql, newItem.with("knowledge_point_id", missing).insert(), 1452, "fk_items_kp");
        rejected(sql, attempt2.with("item_id", missing).insert(), 1452, "fk_attempts_item");
        rejected(sql, model2.with("user_id", missing).insert(), 1452, "fk_models_user");
        rejected(sql, model2.with("knowledge_point_id", missing).insert(), 1452, "fk_models_kp");
        rejected(sql, command2.with("user_id", missing).insert(), 1452, "fk_commands_user");

        // Give each probe its own parent row where a table has multiple inbound foreign keys.
        Row user3 = user2.with("id", base - 2, "account_code", "'" + tag + "_3'");
        Row user4 = user2.with("id", base - 3, "account_code", "'" + tag + "_4'");
        Row kp3 = kp2.with("id", base - 2, "code", "'" + tag + "_3'",
                "sort_order", Long.parseLong(kp2.value("sort_order")) + 1);
        Row kp4 = kp3.with("id", base - 3, "code", "'" + tag + "_4'",
                "sort_order", Long.parseLong(kp3.value("sort_order")) + 1);
        Row question4 = question3.with("id", base - 3, "code", "'" + tag + "_4'", "knowledge_point_id", base - 1);
        insert(sql, user2, user3, user4, kp3, kp4, question4,
                session2.with("id", base - 3, "user_id", base - 1),
                model2.with("user_id", base - 2, "knowledge_point_id", base - 3),
                command2.with("user_id", base - 3),
                newItem.with("knowledge_point_id", base - 2));
        restrict(sql, "knowledge_points", base - 1, missing, "fk_questions_kp");
        restrict(sql, "users", base - 1, missing, "fk_sessions_user");
        restrict(sql, "practice_sessions", base - 1, missing, "fk_items_session");
        restrict(sql, "questions", base - 2, missing, "fk_items_question");
        restrict(sql, "knowledge_points", base - 2, missing, "fk_items_kp");
        restrict(sql, "knowledge_points", base - 3, missing, "fk_models_kp");
        restrict(sql, "session_items", base, missing, "fk_attempts_item");
        restrict(sql, "users", base - 2, missing, "fk_models_user");
        restrict(sql, "users", base - 3, missing, "fk_commands_user");
    }

    private static void restrict(Statement sql, String parent, long fixtureId, long missing, String constraint) throws SQLException {
        rejected(sql, "UPDATE " + parent + " SET id=" + missing + " WHERE id=" + fixtureId, 1451, constraint);
        assertThat(scalar(sql, "SELECT COUNT(*) FROM " + parent + " WHERE id=" + fixtureId)).isEqualTo(1);
    }

    private static void checks(Statement sql, Row good, Map<String, Row> negatives) throws SQLException {
        sql.execute("SAVEPOINT check_positive");
        insert(sql, good);
        sql.execute("ROLLBACK TO SAVEPOINT check_positive");
        sql.execute("RELEASE SAVEPOINT check_positive");
        for (var test : negatives.entrySet()) {
            rejected(sql, test.getValue().insert(), 3819, test.getKey());
        }
    }

    private static void rejected(Statement sql, String operation, int code, String constraint) throws SQLException {
        sql.execute("SAVEPOINT constraint_probe");
        try {
            SQLException rejected = assertThrows(SQLException.class, () -> sql.executeUpdate(operation), constraint);
            assertThat(rejected.getErrorCode()).as("MySQL error for %s", constraint).isEqualTo(code);
            assertThat(rejected.getMessage()).contains(constraint);
        } finally {
            sql.execute("ROLLBACK TO SAVEPOINT constraint_probe");
            sql.execute("RELEASE SAVEPOINT constraint_probe");
        }
    }

    private static void insert(Statement sql, Row... rows) throws SQLException {
        for (Row row : rows) {
            assertThat(sql.executeUpdate(row.insert())).as("legal fixture insert in %s", row.table()).isEqualTo(1);
        }
    }

    private static List<Long> counts(Statement sql) throws SQLException {
        var counts = new ArrayList<Long>();
        for (String table : TABLES) {
            counts.add(scalar(sql, "SELECT COUNT(*) FROM " + table));
        }
        return counts;
    }

    private static List<String> users(Statement sql) throws SQLException {
        var users = new ArrayList<String>();
        try (var rows = sql.executeQuery("SELECT id,account_code,role,status FROM users ORDER BY id")) {
            while (rows.next()) {
                users.add(rows.getLong(1) + ":" + rows.getString(2) + ":" + rows.getString(3) + ":" + rows.getString(4));
            }
        }
        return users;
    }

    private static long scalar(Statement sql, String query) throws SQLException {
        try (var result = sql.executeQuery(query)) {
            assertThat(result.next()).isTrue();
            return result.getLong(1);
        }
    }

    private record Row(String table, List<String> columns, List<String> values) {
        Row(String table, String columns, Object... values) {
            this(table, List.of(columns.split(",")), java.util.Arrays.stream(values).map(Object::toString).toList());
            assertThat(this.columns).hasSameSizeAs(this.values);
        }

        Row with(Object... changes) {
            var copy = new ArrayList<>(values);
            for (int i = 0; i < changes.length; i += 2) {
                copy.set(columns.indexOf(changes[i]), changes[i + 1].toString());
            }
            return new Row(table, columns, copy);
        }

        String value(String column) {
            return values.get(columns.indexOf(column));
        }

        String insert() {
            return "INSERT INTO " + table + " (" + String.join(",", columns) + ") VALUES (" + String.join(",", values) + ")";
        }
    }
}
