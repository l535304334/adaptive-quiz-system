package app.quiz.question;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class DemoSeedImportTest {
    private static final String UUID = "12345678-1234-1234-1234-123456789abc";
    private static final String DATADIR = Path.of("course-fixture", "data").toAbsolutePath().normalize().toString();
    private static final DemoSeedImport.Target TARGET = new DemoSeedImport.Target(UUID, Path.of(DATADIR).normalize(),
            "8.0.42", "fixture@localhost");

    private static final String FORMAL_SCHEMA = "quiz_course_fixture";
    private static final String FORMAL_URL = "jdbc:mysql://127.0.0.1:3307/" + FORMAL_SCHEMA;
    private static final DemoSeedImport.Target FORMAL_TARGET = new DemoSeedImport.Target(UUID, Path.of(DATADIR).normalize(),
            "8.0.42", "fixture@localhost", FORMAL_SCHEMA);

    @Test
    void requiresAnExplicitWriteGateAndExactPayloadFingerprint() {
        assertThatThrownBy(() -> DemoSeedImport.target(Map.of())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> DemoSeedImport.target(Map.of("QUIZ_DEMO_SEED_WRITE_ALLOWED", "true")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("explicit course");
        assertThatThrownBy(() -> DemoSeedImport.parse("{}".getBytes(StandardCharsets.UTF_8), "invalid"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SHA-256");
    }

    @Test
    void formalCoverageAndImportPermissionAreIndependentFromDemo() throws Exception {
        var json = new ObjectMapper();
        var payload = json.createObjectNode().put("format", "validated-formal-v1");
        var rows = payload.putArray("questions");
        for (int chapter = 1; chapter <= 8; chapter++) {
            for (String difficulty : List.of("EASY", "MEDIUM", "HARD")) {
                for (int n = 1; n <= 5; n++) {
                    var row = rows.addObject();
                    row.put("chapterCode", "DS0" + chapter).put("code", "fixture-" + chapter + difficulty + n)
                            .put("revision", 1).put("difficulty", difficulty).put("type", n == 5 ? "TRUE_FALSE" : n == 4 ? "MULTIPLE" : "SINGLE")
                            .put("stem", "fixture stem").put("explanation", "fixture explanation")
                            .put("sourceRef", "local-fixture").put("reviewRef", "fixture-review-" + chapter + difficulty + n)
                            .put("reviewStatus", "APPROVED");
                    if (n == 5) {
                        row.put("answer", true);
                        var options = row.putArray("options");
                        options.addObject().put("key", "true").put("text", "true");
                        options.addObject().put("key", "false").put("text", "false");
                    } else {
                        row.putArray("answer").add("A");
                        var options = row.putArray("options");
                        options.addObject().put("key", "A").put("text", "first");
                        options.addObject().put("key", "B").put("text", "second");
                    }
                }
            }
        }
        byte[] valid = json.writeValueAsBytes(payload);
        assertThat(DemoSeedImport.parse(valid, digest(valid), true)).hasSize(120);
        assertThatThrownBy(() -> DemoSeedImport.parse(valid, digest(valid))).isInstanceOf(IllegalArgumentException.class);
        var multiple = (com.fasterxml.jackson.databind.node.ObjectNode) rows.get(3);
        multiple.put("type", "SINGLE");
        byte[] wrongTypeCounts = json.writeValueAsBytes(payload);
        assertThatThrownBy(() -> DemoSeedImport.parse(wrongTypeCounts, digest(wrongTypeCounts), true))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("question type counts");
        multiple.put("type", "MULTIPLE");
        var second = (com.fasterxml.jackson.databind.node.ObjectNode) rows.get(1);
        String secondReview = second.path("reviewRef").textValue();
        second.put("reviewRef", rows.get(0).path("reviewRef").textValue());
        byte[] duplicateReview = json.writeValueAsBytes(payload);
        assertThatThrownBy(() -> DemoSeedImport.parse(duplicateReview, digest(duplicateReview), true))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid approved seed question");
        second.put("reviewRef", secondReview);
        rows.remove(0);
        byte[] incomplete = json.writeValueAsBytes(payload);
        assertThatThrownBy(() -> DemoSeedImport.parse(incomplete, digest(incomplete), true))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("coverage");
        assertThatThrownBy(() -> FormalSeedImport.target(Map.of("QUIZ_DEMO_SEED_WRITE_ALLOWED", "true")))
                .isInstanceOf(IllegalStateException.class);
        for (String prohibited : List.of(DemoSeedImport.SCHEMA, "quiz_course_m2", "quiz_training_test")) {
            assertThatThrownBy(() -> FormalSeedImport.target(Map.of("QUIZ_FORMAL_SEED_WRITE_ALLOWED", "true",
                    "QUIZ_FORMAL_SEED_DB_URL", "jdbc:mysql://127.0.0.1:3307/" + prohibited)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("separately authorized");
        }
    }

    @Test
    void formalTargetRequiresPinnedIdentityAndExactUrl(@TempDir Path workspace) throws Exception {
        var document = new ObjectMapper().createObjectNode().put("jdbcUrl", FORMAL_URL)
                .put("serverUuid", UUID).put("dataDirectory", DATADIR).put("serverVersion", "8.0.42")
                .put("account", "fixture@localhost");
        byte[] content = new ObjectMapper().writeValueAsBytes(document);
        Path file = Files.write(workspace.resolve("approval.json"), content);
        var settings = new HashMap<>(Map.of("QUIZ_FORMAL_SEED_WRITE_ALLOWED", "true", "QUIZ_FORMAL_SEED_DB_URL", FORMAL_URL,
                "QUIZ_FORMAL_SEED_TARGET_APPROVAL_FILE", file.toString(), "QUIZ_FORMAL_SEED_TARGET_APPROVAL_SHA256", digest(content)));

        assertThat(FormalSeedImport.target(settings)).isEqualTo(FORMAL_TARGET);
        settings.remove("QUIZ_FORMAL_SEED_DB_URL");
        assertThatThrownBy(() -> FormalSeedImport.target(settings)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("QUIZ_FORMAL_SEED_DB_URL");
        settings.put("QUIZ_FORMAL_SEED_DB_URL", FORMAL_URL + "_other");
        assertThatThrownBy(() -> FormalSeedImport.target(settings)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not match the approved target");
        settings.put("QUIZ_FORMAL_SEED_DB_URL", FORMAL_URL);
        Files.writeString(file, "{}");
        assertThatThrownBy(() -> FormalSeedImport.target(settings)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SHA-256");
        settings.remove("QUIZ_FORMAL_SEED_TARGET_APPROVAL_FILE");
        settings.put("QUIZ_FORMAL_SEED_EXPECTED_UUID", UUID);
        settings.put("QUIZ_FORMAL_SEED_EXPECTED_DATADIR", DATADIR);
        settings.put("QUIZ_FORMAL_SEED_EXPECTED_VERSION", "8.0.42");
        settings.put("QUIZ_FORMAL_SEED_EXPECTED_ACCOUNT", "fixture@localhost");
        assertThatThrownBy(() -> FormalSeedImport.target(settings)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("QUIZ_FORMAL_SEED_TARGET_APPROVAL_FILE");
    }

    @Test
    void formalImportRejectsReportedDemoAndWrongSchemasAndWrongUuid() throws Exception {
        for (String schema : List.of(DemoSeedImport.SCHEMA, "quiz_course_m2", "quiz_course_fixture_other")) {
            assertFormalIdentityRejected(connection(UUID, schema));
        }
        assertFormalIdentityRejected(connection("11111111-1111-1111-1111-111111111111", FORMAL_SCHEMA));
    }

    private static void assertFormalIdentityRejected(Connection connection) throws Exception {
        assertThatThrownBy(() -> DemoSeedImport.apply(connection, FORMAL_TARGET, List.of(row()), true))
                .isInstanceOf(SQLException.class).hasMessageContaining("authorized target identity");
        verify(connection, never()).setAutoCommit(false);
        verify(connection, never()).prepareStatement(contains("INSERT"));
        verify(connection, never()).commit();
    }

    @Test
    void formalIdentityQueryFailureStopsBeforeBeginningWriteTransaction() throws Exception {
        var connection = connection(UUID, FORMAL_SCHEMA);
        var identity = mock(PreparedStatement.class);
        var failure = new SQLException("identity query failed", "08006");
        when(connection.prepareStatement(contains("SELECT @@server_uuid"))).thenReturn(identity);
        when(identity.executeQuery()).thenThrow(failure);
        assertThatThrownBy(() -> DemoSeedImport.apply(connection, FORMAL_TARGET, List.of(row()), true))
                .isSameAs(failure);
        verify(connection, never()).setAutoCommit(false);
        verify(connection, never()).prepareStatement(contains("INSERT"));
        verify(connection, never()).commit();
    }

    @Test
    void formalInsertPermissionDeniedRollsBack() throws Exception {
        var connection = connection(UUID, FORMAL_SCHEMA);
        var verification = mock(PreparedStatement.class);
        when(verification.executeQuery()).thenReturn(mock(ResultSet.class));
        when(connection.prepareStatement(contains("FROM questions WHERE code="))).thenReturn(verification);
        var insert = mock(PreparedStatement.class);
        var denied = new SQLException("INSERT command denied", "42000", 1142);
        when(insert.executeUpdate()).thenThrow(denied);
        when(connection.prepareStatement(contains("INSERT INTO questions"))).thenReturn(insert);
        assertThatThrownBy(() -> DemoSeedImport.apply(connection, FORMAL_TARGET, List.of(row()), true))
                .isSameAs(denied);
        var ordered = inOrder(insert, connection);
        ordered.verify(insert).executeUpdate();
        ordered.verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void verifiedFormalInstanceReadsBackFirstImportAndExactRepeat() throws Exception {
        var connection = connection(UUID, FORMAL_SCHEMA);
        var row = row();
        var verification = mock(PreparedStatement.class);
        var absent = mock(ResultSet.class);
        var firstReadback = existingQuestion("stem");
        var repeatReadback = existingQuestion("stem");
        when(verification.executeQuery()).thenReturn(absent, firstReadback, repeatReadback);
        when(connection.prepareStatement(contains("FROM questions WHERE code="))).thenReturn(verification);
        var insert = mock(PreparedStatement.class);
        when(insert.executeUpdate()).thenReturn(1);
        when(connection.prepareStatement(contains("INSERT INTO questions"))).thenReturn(insert);

        assertThat(DemoSeedImport.apply(connection, FORMAL_TARGET, List.of(row), true)).containsEntry("DS02/MEDIUM", 1);
        assertThat(DemoSeedImport.apply(connection, FORMAL_TARGET, List.of(row), true)).containsEntry("DS02/MEDIUM", 1);
        verify(insert).executeUpdate();
        verify(connection, times(2)).commit();
        verify(connection, never()).rollback();
    }

    private static String digest(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    @Test
    void formalImportRejectsAnotherPublishedPopulationBeforeInsert() throws Exception {
        var connection = connection(UUID, FORMAL_SCHEMA);
        var statement = mock(PreparedStatement.class);
        var result = mock(ResultSet.class);
        when(result.next()).thenReturn(true);
        when(result.getString(1)).thenReturn("OUTSIDE-APPROVED-CODE");
        when(statement.executeQuery()).thenReturn(result);
        when(connection.prepareStatement(startsWith("SELECT code FROM questions")))
                .thenReturn(statement);
        assertThatThrownBy(() -> DemoSeedImport.apply(connection, FORMAL_TARGET, List.of(row()), true))
                .isInstanceOf(SQLException.class).hasMessageContaining("outside the formal batch");
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(connection, never()).prepareStatement(contains("INSERT"));
    }

    @Test
    void formalBatchRollsBackEarlierInsertsWhenALaterQuestionConflicts() throws Exception {
        var connection = connection(UUID, FORMAL_SCHEMA);
        var verification = mock(PreparedStatement.class);
        var notYetPresent = mock(ResultSet.class);
        var inserted = existingQuestion("stem");
        var conflicting = existingQuestion("conflicting stem");
        when(verification.executeQuery()).thenReturn(notYetPresent, inserted, conflicting);
        when(connection.prepareStatement(contains("FROM questions WHERE code=")))
                .thenReturn(verification);
        var insert = mock(PreparedStatement.class);
        when(insert.executeUpdate()).thenReturn(1);
        when(connection.prepareStatement(contains("INSERT INTO questions"))).thenReturn(insert);
        var first = row();
        var second = new DemoSeedImport.Row("DS02", "DIFFERENT-CODE", 1, first.type(), first.difficulty(),
                first.stem(), first.options(), first.answer(), first.explanation(), first.sourceRef(), "different-review");
        assertThatThrownBy(() -> DemoSeedImport.apply(connection, FORMAL_TARGET, List.of(first, second), true))
                .isInstanceOf(SQLException.class).hasMessageContaining("different content");
        var ordered = inOrder(insert, connection);
        ordered.verify(insert).executeUpdate();
        ordered.verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void wrongServerUuidStopsBeforeBeginningWriteTransaction() throws Exception {
        var connection = connection("11111111-1111-1111-1111-111111111111");
        assertThatThrownBy(() -> DemoSeedImport.apply(connection, TARGET, List.of(row())))
                .isInstanceOf(SQLException.class).hasMessageContaining("identity");
        verify(connection, never()).setAutoCommit(false);
        verify(connection, never()).commit();
        verify(connection, never()).prepareStatement(contains("INSERT"));
    }

    @Test
    void nonTransactionalTableStopsBeforeAnyWrite() throws Exception {
        var connection = connection(UUID);
        var wrongEngine = tableMetadata(1);
        when(connection.prepareStatement(contains("FROM information_schema.TABLES")))
                .thenReturn(wrongEngine);
        assertThatThrownBy(() -> DemoSeedImport.apply(connection, TARGET, List.of(row())))
                .isInstanceOf(SQLException.class).hasMessageContaining("InnoDB");
        verify(connection, never()).setAutoCommit(false);
        verify(connection, never()).prepareStatement(contains("INSERT"));
    }

    @Test
    void insertsBooleanAnswerThenReadsBackBeforeCommit() throws Exception {
        var connection = connection(UUID);
        var first = mock(ResultSet.class);
        var expected = existingQuestion("stem");
        var questionSelect = mock(PreparedStatement.class);
        when(questionSelect.executeQuery()).thenReturn(first, expected);
        when(connection.prepareStatement(contains("FROM questions WHERE")))
                .thenReturn(questionSelect);
        var insert = mock(PreparedStatement.class);
        when(insert.executeUpdate()).thenReturn(1);
        when(connection.prepareStatement(contains("INSERT INTO questions")))
                .thenReturn(insert);

        assertThat(DemoSeedImport.apply(connection, TARGET, List.of(row()))).containsEntry("DS02", 1);
        verify(insert).setObject(7, "false");
        verify(insert).setObject(10, "review-fixture");
        var order = inOrder(insert, questionSelect, connection);
        order.verify(questionSelect).executeQuery();
        order.verify(insert).executeUpdate();
        order.verify(questionSelect).executeQuery();
        order.verify(connection).commit();
    }

    @Test
    void exactReimportDoesNotInsertAgainAndConflictingRevisionRollsBack() throws Exception {
        var intact = connection(UUID);
        var exact = mock(PreparedStatement.class);
        when(exact.executeQuery()).thenAnswer(call -> existingQuestion("stem"));
        when(intact.prepareStatement(contains("FROM questions WHERE"))).thenReturn(exact);
        assertThat(DemoSeedImport.apply(intact, TARGET, List.of(row()))).containsEntry("DS02", 1);
        verify(intact, never()).prepareStatement(contains("INSERT"));
        verify(intact).commit();

        var conflict = connection(UUID);
        var mismatched = mock(PreparedStatement.class);
        var differingQuestion = existingQuestion("different stem");
        when(mismatched.executeQuery()).thenReturn(differingQuestion);
        when(conflict.prepareStatement(contains("FROM questions WHERE"))).thenReturn(mismatched);
        assertThatThrownBy(() -> DemoSeedImport.apply(conflict, TARGET, List.of(row())))
                .isInstanceOf(SQLException.class).hasMessageContaining("different content");
        verify(conflict).rollback();
        verify(conflict, never()).commit();
    }

    private static Connection connection(String uuid) throws Exception {
        return connection(uuid, DemoSeedImport.SCHEMA);
    }

    private static Connection connection(String uuid, String schema) throws Exception {
        var connection = mock(Connection.class);
        var identity = mock(PreparedStatement.class);
        var response = mock(ResultSet.class);
        when(response.next()).thenReturn(true);
        when(response.getString(1)).thenReturn(uuid);
        when(response.getString(2)).thenReturn(DATADIR);
        when(response.getString(3)).thenReturn("8.0.42");
        when(response.getString(4)).thenReturn(schema);
        when(response.getString(5)).thenReturn("fixture@localhost");
        when(response.getString(6)).thenReturn("NONE");
        when(response.getString(7)).thenReturn("+00:00");
        when(response.getString(8)).thenReturn("utf8mb4");
        when(response.getInt(9)).thenReturn(3307);
        when(identity.executeQuery()).thenReturn(response);
        when(connection.prepareStatement(contains("SELECT @@server_uuid")))
                .thenReturn(identity);
        var properTables = tableMetadata(2);
        when(connection.prepareStatement(contains("FROM information_schema.TABLES")))
                .thenReturn(properTables);
        when(connection.prepareStatement(contains("FROM knowledge_points WHERE")))
                .thenAnswer(call -> {
                    var statement = mock(PreparedStatement.class);
                    var chapterCode = new AtomicReference<String>();
                    doAnswer(parameter -> {
                        chapterCode.set(parameter.getArgument(1));
                        return null;
                    }).when(statement).setObject(eq(1), anyString());
                    when(statement.executeQuery()).thenAnswer(query -> {
                        int number = Integer.parseInt(chapterCode.get().substring(2));
                        var chapter = mock(ResultSet.class);
                        when(chapter.next()).thenReturn(true);
                        when(chapter.getLong(1)).thenReturn((long) number);
                        when(chapter.getString(2)).thenReturn(List.of("绪论与复杂度", "线性表", "栈、队列与数组",
                                "串", "树与二叉树", "图", "查找", "排序").get(number - 1));
                        when(chapter.getInt(3)).thenReturn(number);
                        when(chapter.getInt(4)).thenReturn(1);
                        return chapter;
                    });
                    return statement;
                });
        if (FORMAL_SCHEMA.equals(schema)) {
            var population = mock(PreparedStatement.class);
            when(population.executeQuery()).thenReturn(mock(ResultSet.class));
            when(connection.prepareStatement(startsWith("SELECT code FROM questions"))).thenReturn(population);
        }
        return connection;
    }

    private static PreparedStatement tableMetadata(int count) throws Exception {
        var statement = mock(PreparedStatement.class);
        var result = mock(ResultSet.class);
        when(result.next()).thenReturn(true);
        when(result.getInt(1)).thenReturn(count);
        when(statement.executeQuery()).thenReturn(result);
        return statement;
    }

    private static DemoSeedImport.Row row() throws Exception {
        return new DemoSeedImport.Row("DS02", "DEMO_TEST", 1, "TRUE_FALSE", "MEDIUM", "stem",
                new ObjectMapper().readTree("[{\"key\":\"true\",\"text\":\"Yes\"},{\"key\":\"false\",\"text\":\"No\"}]"),
                new ObjectMapper().readTree("false"), "explanation", "source", "review-fixture");
    }

    private static ResultSet existingQuestion(String stem) throws Exception {
        var result = mock(ResultSet.class);
        when(result.next()).thenReturn(true);
        when(result.getLong(1)).thenReturn(2L);
        when(result.getInt(2)).thenReturn(1);
        when(result.getString(3)).thenReturn("TRUE_FALSE");
        when(result.getString(4)).thenReturn("MEDIUM");
        when(result.getString(5)).thenReturn(stem);
        when(result.getString(6)).thenReturn(row().options().toString());
        when(result.getString(7)).thenReturn("false");
        when(result.getString(8)).thenReturn("explanation");
        when(result.getString(9)).thenReturn("APPROVED");
        when(result.getString(10)).thenReturn("source");
        when(result.getString(11)).thenReturn("review-fixture");
        return result;
    }
}
