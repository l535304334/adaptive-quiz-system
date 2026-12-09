package app.quiz;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Offline checks of migration scope and critical schema declarations. */
class SchemaContractTest {
    private static final Pattern CREATE_TABLE = Pattern.compile(
            "CREATE TABLE ([a-z_]+) \\((.*)\\) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin");
    private static final Map<String, String> tables = new LinkedHashMap<>();

    @BeforeAll
    static void readMigration() throws IOException {
        try (InputStream resource = SchemaContractTest.class.getResourceAsStream("/db/migration/V1__baseline.sql")) {
            assertThat(resource).as("versioned baseline migration").isNotNull();
            String sql = new String(resource.readAllBytes(), StandardCharsets.UTF_8)
                    .replaceAll("(?m)^\\s*--[^\\r\\n]*", "")
                    .replaceAll("\\s+", " ").strip();
            for (String statement : sql.split(";")) {
                var match = CREATE_TABLE.matcher(statement.strip());
                assertThat(match.matches()).as("unqualified InnoDB CREATE TABLE statement: %s", statement).isTrue();
                assertThat(tables.put(match.group(1), match.group(2))).as("table declared once").isNull();
            }
        }
    }

    @Test
    void baselineCreatesOnlyTheEightBusinessTablesInDependencyOrder() {
        assertThat(tables.keySet()).containsExactly("users", "knowledge_points", "questions", "practice_sessions",
                "session_items", "answer_attempts", "linucb_model_states", "command_idempotency");
        assertThat(tables.values()).allSatisfy(table -> assertThat(table)
                .contains("PRIMARY KEY (id)")
                .doesNotContain("CURRENT_TIMESTAMP", "NOW()"));
    }

    @Test
    void activeAndIssuedUniqueKeysLeaveHistoricalRowsUnconstrained() {
        assertThat(tables.get("practice_sessions"))
                .contains("CASE WHEN status = 'ACTIVE' THEN user_id ELSE NULL END")
                .contains("UNIQUE KEY uq_session_active (active_user_id)");
        assertThat(tables.get("session_items"))
                .contains("CASE WHEN status = 'ISSUED' THEN session_id ELSE NULL END")
                .contains("UNIQUE KEY uq_item_issued (issued_session_id)")
                .contains("UNIQUE KEY uq_item_question (session_id, question_id)");
    }

    @Test
    void uniqueAccountAttemptModelAndCommandScopesArePresent() {
        assertThat(tables.get("users")).contains("UNIQUE KEY uq_users_account (account_code)");
        assertThat(tables.get("answer_attempts")).contains("UNIQUE KEY uq_attempt_item (item_id)");
        assertThat(tables.get("linucb_model_states"))
                .contains("UNIQUE KEY uq_model_user_chapter (user_id, knowledge_point_id)");
        assertThat(tables.get("command_idempotency"))
                .contains("UNIQUE KEY uq_command_scope (user_id, command_type, idempotency_key)");
    }

    @Test
    void allForeignKeysExplicitlyPreserveRelatedHistory() {
        Pattern reference = Pattern.compile("FOREIGN KEY \\([a-z_]+\\) REFERENCES [a-z_]+ \\(id\\)");
        Pattern restrict = Pattern.compile(reference.pattern() + " ON DELETE RESTRICT ON UPDATE RESTRICT");
        long references = tables.values().stream().mapToLong(table -> reference.matcher(table).results().count()).sum();
        long restrictive = tables.values().stream().mapToLong(table -> restrict.matcher(table).results().count()).sum();
        assertThat(references).isEqualTo(9);
        assertThat(restrictive).isEqualTo(references);
    }
}
