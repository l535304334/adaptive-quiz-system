package app.quiz.question;

import app.quiz.shared.CourseDatabaseTarget;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Repository;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static app.quiz.question.QuestionFailure.Kind.*;

@Repository
@ConditionalOnProperty(name = "QUIZ_QUESTION_DB_ENABLED", havingValue = "true")
class QuestionRepository {
    private static final String COLUMNS = """
            id,code,knowledge_point_id,question_type,difficulty,stem,options_json,answer_keys_json,explanation,
            source_ref,review_ref,review_status,revision,created_at,updated_at""";

    private final ConnectionSource connections;
    private final boolean writesEnabled;
    private final ReviewCatalog reviews;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    QuestionRepository(Environment environment, Clock clock) {
        this(connections(environment), environment.getProperty("QUIZ_QUESTION_DB_WRITE_ENABLED", Boolean.class, false),
                ReviewCatalog.configured(environment), clock);
    }

    QuestionRepository(ConnectionSource connections, boolean writesEnabled, ReviewCatalog reviews, Clock clock) {
        this.connections = connections;
        this.writesEnabled = writesEnabled;
        this.reviews = reviews;
        this.clock = clock;
    }

    List<ChapterView> chapters() {
        return read(connection -> {
            try (PreparedStatement query = statement(connection, """
                    SELECT id,code,name FROM knowledge_points WHERE enabled=1 ORDER BY sort_order,id
                    """); ResultSet rows = query.executeQuery()) {
                var chapters = new ArrayList<ChapterView>();
                while (rows.next()) chapters.add(new ChapterView(rows.getString(1), rows.getString(2), rows.getString(3)));
                return List.copyOf(chapters);
            }
        });
    }

    Page<AdminQuestionView> list(int page, int pageSize, Long chapter, String status) {
        return read(connection -> {
            String where = " FROM questions WHERE 1=1";
            var parameters = new ArrayList<>();
            if (chapter != null) {
                where += " AND knowledge_point_id=?";
                parameters.add(chapter);
            }
            if (status != null) {
                where += " AND review_status=?";
                parameters.add(status);
            }
            long total;
            try (PreparedStatement count = statement(connection, "SELECT COUNT(*)" + where, parameters.toArray());
                 ResultSet row = count.executeQuery()) {
                if (!row.next()) throw new SQLException("Missing question count");
                total = row.getLong(1);
            }
            parameters.add(pageSize);
            parameters.add((long) (page - 1) * pageSize);
            try (PreparedStatement select = statement(connection, "SELECT " + COLUMNS + where
                    + " ORDER BY id DESC LIMIT ? OFFSET ?", parameters.toArray()); ResultSet rows = select.executeQuery()) {
                var items = new ArrayList<AdminQuestionView>();
                while (rows.next()) items.add(view(rows));
                return new Page<>(List.copyOf(items), page, pageSize, total);
            }
        });
    }

    AdminQuestionView detail(long id) {
        return read(connection -> required(connection, id));
    }

    AdminQuestionView create(QuestionInput input) {
        return write(connection -> {
            validatePublication(connection, input, 1);
            LocalDateTime now = now();
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO questions (code,knowledge_point_id,question_type,difficulty,stem,options_json,
                        answer_keys_json,explanation,source_ref,review_ref,review_status,created_at,updated_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                bind(insert, input.code(), input.chapterId(), input.type(), input.difficulty(), input.stem(),
                        options(input), input.answerKeys().toString(), input.explanation(), input.sourceRef(),
                        input.reviewRef(), input.reviewStatus(), now, now);
                if (insert.executeUpdate() != 1) throw new SQLException("Unexpected question insert count");
                try (ResultSet keys = insert.getGeneratedKeys()) {
                    if (!keys.next() || keys.getLong(1) < 1) throw new SQLException("Missing generated question ID");
                    return required(connection, keys.getLong(1));
                }
            } catch (SQLException error) {
                if (error.getErrorCode() == 1062) throw INVALID_QUESTION.reject();
                throw error;
            }
        });
    }

    AdminQuestionView update(long id, int expectedRevision, QuestionInput input) {
        return write(connection -> {
            AdminQuestionView current = requireRevision(connection, id, expectedRevision);
            if (!current.code().equals(input.code())) throw INVALID_QUESTION.reject();
            validatePublication(connection, input, expectedRevision + 1);
            try (PreparedStatement update = statement(connection, """
                    UPDATE questions SET knowledge_point_id=?,question_type=?,difficulty=?,stem=?,options_json=?,
                        answer_keys_json=?,explanation=?,source_ref=?,review_ref=?,review_status=?,
                        revision=revision+1,updated_at=? WHERE id=? AND revision=?
                    """, input.chapterId(), input.type(), input.difficulty(), input.stem(), options(input),
                    input.answerKeys().toString(), input.explanation(), input.sourceRef(), input.reviewRef(),
                    input.reviewStatus(), now(), id, expectedRevision)) {
                if (update.executeUpdate() != 1) throw REVISION_CONFLICT.reject();
            }
            return required(connection, id);
        });
    }

    DisableView disable(long id, int expectedRevision) {
        return write(connection -> {
            requireRevision(connection, id, expectedRevision);
            try (PreparedStatement update = statement(connection, """
                    UPDATE questions SET review_status='DISABLED',revision=revision+1,updated_at=? WHERE id=? AND revision=?
                    """, now(), id, expectedRevision)) {
                if (update.executeUpdate() != 1) throw REVISION_CONFLICT.reject();
            }
            return new DisableView(Long.toString(id), expectedRevision + 1, "DISABLED");
        });
    }

    private void validatePublication(Connection connection, QuestionInput input, int revision) throws SQLException {
        try (PreparedStatement query = statement(connection, """
                SELECT code,enabled FROM knowledge_points WHERE id=?
                """, input.chapterId()); ResultSet chapter = query.executeQuery()) {
            if (!chapter.next()) throw INVALID_QUESTION.reject();
            if ("APPROVED".equals(input.reviewStatus()) && !chapter.getBoolean("enabled")) throw INVALID_QUESTION.reject();
            reviews.requireExact(input, chapter.getString("code"), revision);
        }
    }

    private static AdminQuestionView requireRevision(Connection connection, long id, int expected) throws SQLException {
        AdminQuestionView current = required(connection, id);
        if (current.revision() != expected || expected == Integer.MAX_VALUE) throw REVISION_CONFLICT.reject();
        return current;
    }

    private static AdminQuestionView required(Connection connection, long id) throws SQLException {
        try (PreparedStatement select = statement(connection, "SELECT " + COLUMNS + " FROM questions WHERE id=?", id);
             ResultSet row = select.executeQuery()) {
            if (!row.next()) throw NOT_FOUND.reject();
            return view(row);
        }
    }

    private static AdminQuestionView view(ResultSet row) throws SQLException {
        try {
            JsonNode answer = QuestionInput.JSON.readTree(row.getString("answer_keys_json"));
            if (answer == null || !answer.isArray() && !answer.isBoolean()) throw new IllegalStateException();
            return new AdminQuestionView(row.getString("id"), row.getString("code"), row.getString("knowledge_point_id"),
                    row.getString("question_type"), row.getString("difficulty"), row.getString("stem"),
                    QuestionInput.options(QuestionInput.JSON.readTree(row.getString("options_json"))), answer,
                    row.getString("explanation"), row.getString("source_ref"), row.getString("review_ref"),
                    row.getString("review_status"), row.getInt("revision"),
                    row.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                    row.getObject("updated_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
        } catch (java.io.IOException | RuntimeException invalid) {
            throw new SQLException("Invalid stored question shape");
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String options(QuestionInput input) {
        return QuestionInput.JSON.valueToTree(input.options()).toString();
    }

    private static PreparedStatement statement(Connection connection, String sql, Object... values) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            bind(statement, values);
            return statement;
        } catch (SQLException error) {
            statement.close();
            throw error;
        }
    }

    private static void bind(PreparedStatement statement, Object... values) throws SQLException {
        statement.setQueryTimeout(5);
        for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
    }

    private <T> T read(Work<T> work) {
        return execute(work, true);
    }

    private <T> T write(Work<T> work) {
        if (!writesEnabled) throw FORBIDDEN.reject();
        return execute(work, false);
    }

    private <T> T execute(Work<T> work, boolean readOnly) {
        try (Connection connection = connections.open()) {
            connection.setTransactionIsolation(readOnly ? Connection.TRANSACTION_REPEATABLE_READ
                    : Connection.TRANSACTION_READ_COMMITTED);
            connection.setReadOnly(readOnly);
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failed) {
                try {
                    connection.rollback();
                } catch (SQLException cleanup) {
                    failed.addSuppressed(cleanup);
                }
                throw failed;
            }
        } catch (SQLException failure) {
            throw INTERNAL.reject();
        }
    }

    private static ConnectionSource connections(Environment environment) {
        CourseDatabaseTarget target = CourseDatabaseTarget.configured(environment::getProperty);
        if (target == null) throw new IllegalStateException("Question repository requires explicit course JDBC");
        String url = environment.getProperty("QUIZ_QUESTION_DB_URL");
        CourseDatabaseTarget.requireUrl(target, url);
        String user = environment.getProperty("QUIZ_QUESTION_DB_USER", "");
        String password = environment.getProperty("QUIZ_QUESTION_DB_PASSWORD", "");
        if (user.isBlank() || password.isBlank()) throw new IllegalStateException("Question database credentials are absent");
        var properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        properties.setProperty("sslMode", "REQUIRED");
        properties.setProperty("createDatabaseIfNotExist", "false");
        properties.setProperty("autoReconnect", "false");
        properties.setProperty("connectionTimeZone", "+00:00");
        properties.setProperty("forceConnectionTimeZoneToSession", "true");
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "5000");
        return () -> target.verify(DriverManager.getConnection(url, properties));
    }

    @FunctionalInterface
    interface ConnectionSource { Connection open() throws SQLException; }
    @FunctionalInterface
    private interface Work<T> { T run(Connection connection) throws SQLException; }
    record ChapterView(String chapterId, String code, String name) {}
    record Page<T>(List<T> items, int page, int pageSize, long total) {}
    record AdminQuestionView(String questionId, String code, String chapterId, String type, String difficulty,
                             String stem, List<QuestionInput.Option> options, JsonNode answerKeys, String explanation,
                             String sourceRef, String reviewRef, String reviewStatus, int revision, Instant createdAt,
                             Instant updatedAt) {}
    record DisableView(String questionId, int revision, String status) {}
}
