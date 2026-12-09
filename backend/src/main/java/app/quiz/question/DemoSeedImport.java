package app.quiz.question;

import app.quiz.shared.CourseDatabaseTarget;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/** Explicit CLI for a reviewed demo batch on an authorized, independent course instance. */
public final class DemoSeedImport {
    static final String SCHEMA = CourseDatabaseTarget.SCHEMA;
    private static final int MAX_ANSWER_REQUEST_BYTES = 65536;
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Map<String, Chapter> CHAPTERS = Map.of(
            "DS01", new Chapter("绪论与复杂度", 1), "DS02", new Chapter("线性表", 2),
            "DS03", new Chapter("栈、队列与数组", 3), "DS04", new Chapter("串", 4),
            "DS05", new Chapter("树与二叉树", 5), "DS06", new Chapter("图", 6),
            "DS07", new Chapter("查找", 7), "DS08", new Chapter("排序", 8));
    private static final List<String> DEMO_CHAPTERS = List.of("DS01", "DS02");
    private static final Set<String> DIFFICULTIES = Set.of("EASY", "MEDIUM", "HARD");
    private static final Map<String, Integer> FORMAL_TYPE_COUNTS = Map.of("SINGLE", 72, "MULTIPLE", 24, "TRUE_FALSE", 24);

    private DemoSeedImport() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Provide the validated demo import payload path");
        var settings = System.getenv();
        Target expected = target(settings);
        List<Row> batch = parse(Files.readAllBytes(Path.of(args[0])), required(settings, "QUIZ_DEMO_SEED_PAYLOAD_SHA256"));
        System.out.println("COMMITTED approved demo questions: " + connectAndApply(expected, batch,
                required(settings, "QUIZ_DEMO_SEED_USER"), required(settings, "QUIZ_DEMO_SEED_PASSWORD"), false));
    }

    static Map<String, Integer> connectAndApply(Target target, List<Row> batch, String user, String password,
                                                boolean formal) throws SQLException, IOException {
        var properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        properties.setProperty("sslMode", "REQUIRED");
        properties.setProperty("connectionTimeZone", "+00:00");
        properties.setProperty("forceConnectionTimeZoneToSession", "true");
        properties.setProperty("createDatabaseIfNotExist", "false");
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "15000");
        try (var connection = DriverManager.getConnection("jdbc:mysql://127.0.0.1:"
                + CourseDatabaseTarget.PORT + "/" + target.schema(), properties)) {
            return apply(connection, target, batch, formal);
        }
    }

    static Target target(Map<String, String> settings) {
        if (!"true".equals(settings.get("QUIZ_DEMO_SEED_WRITE_ALLOWED"))) {
            throw new IllegalStateException("Demo seed writes require the approved course import environment");
        }
        CourseDatabaseTarget course = CourseDatabaseTarget.configured(settings::get);
        if (course == null || !SCHEMA.equals(course.schema())) {
            throw new IllegalStateException("Demo import requires the explicit course M1 JDBC profile");
        }
        CourseDatabaseTarget.requireUrl(course, required(settings, "QUIZ_DEMO_SEED_DB_URL"));
        Path dir = Path.of(required(settings, "QUIZ_DEMO_SEED_EXPECTED_DATADIR")).normalize();
        if (!dir.isAbsolute()) throw new IllegalArgumentException("Expected an absolute MySQL data directory");
        return new Target(course.uuid(), dir, required(settings, "QUIZ_DEMO_SEED_EXPECTED_VERSION"),
                required(settings, "QUIZ_DEMO_SEED_EXPECTED_ACCOUNT"));
    }

    static List<Row> parse(byte[] bytes, String approvedSha256) throws IOException, NoSuchAlgorithmException {
        return parse(bytes, approvedSha256, false);
    }

    static List<Row> parse(byte[] bytes, String approvedSha256, boolean formal) throws IOException, NoSuchAlgorithmException {
        String actualHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        if (!actualHash.equalsIgnoreCase(approvedSha256)) throw new IllegalArgumentException("Unapproved import payload SHA-256");
        JsonNode doc = JSON.readTree(bytes);
        String format = formal ? "validated-formal-v1" : "validated-demo-v1";
        if (doc == null || !format.equals(doc.path("format").asText()) || !doc.path("questions").isArray()) {
            throw new IllegalArgumentException("Expected " + format + " payload");
        }
        var rows = new ArrayList<Row>();
        var seen = new HashSet<String>();
        var reviews = new HashSet<String>();
        var typeCounts = new HashMap<String, Integer>();
        var counts = new HashMap<String, Integer>();
        for (JsonNode value : doc.path("questions")) {
            String code = text(value, "code");
            String chapter = text(value, "chapterCode");
            String type = text(value, "type");
            String difficulty = text(value, "difficulty");
            String review = text(value, "reviewRef");
            JsonNode revision = value.path("revision");
            JsonNode answer = value.path("answer");
            JsonNode options = value.path("options");
            if (!code.matches("[A-Za-z0-9_-]{1,64}") || !seen.add(code) || !CHAPTERS.containsKey(chapter)
                    || (formal ? !DIFFICULTIES.contains(difficulty) : !DEMO_CHAPTERS.contains(chapter) || !"MEDIUM".equals(difficulty))
                    || !"APPROVED".equals(value.path("reviewStatus").asText())
                    || !revision.isIntegralNumber() || !revision.canConvertToInt() || revision.intValue() < 1
                    || !options.isArray() || options.size() < 2
                    || formal && !reviews.add(review)
                    || !FORMAL_TYPE_COUNTS.containsKey(type)
                    || ("TRUE_FALSE".equals(type) ? !answer.isBoolean() : !answer.isArray() || answer.isEmpty())) {
                throw new IllegalArgumentException("Invalid approved seed question " + code);
            }
            counts.merge(chapter + "/" + difficulty, 1, Integer::sum);
            typeCounts.merge(type, 1, Integer::sum);
            verifyOptions(options, type, answer, code);
            rows.add(new Row(chapter, code, revision.intValue(), type, difficulty, text(value, "stem"), options, answer,
                    text(value, "explanation"), text(value, "sourceRef"), review));
        }
        if (formal) {
            if (rows.size() != 120 || counts.size() != 24 || counts.values().stream().anyMatch(count -> count != 5)) {
                throw new IllegalArgumentException("Formal coverage must contain all 24 chapter/difficulty cells of five");
            }
            if (!FORMAL_TYPE_COUNTS.equals(typeCounts)) {
                throw new IllegalArgumentException("Formal question type counts must be SINGLE=72, MULTIPLE=24, TRUE_FALSE=24");
            }
        } else if (typeCounts.size() != 3 || DEMO_CHAPTERS.stream().anyMatch(chapter -> counts.getOrDefault(chapter + "/MEDIUM", 0) < 2)) {
            throw new IllegalArgumentException("Expected two medium questions per demo chapter and all three types");
        }
        return List.copyOf(rows);
    }

    private static void verifyOptions(JsonNode options, String type, JsonNode answer, String code) throws IOException {
        var keys = new HashSet<String>();
        for (JsonNode option : options) {
            String key = text(option, "key");
            text(option, "text");
            if (!key.matches("[A-Za-z0-9_-]+") || !keys.add(key)) {
                throw new IllegalArgumentException("Invalid demo options for " + code);
            }
        }
        if ("TRUE_FALSE".equals(type)) {
            if (!keys.equals(Set.of("true", "false"))) throw new IllegalArgumentException("Invalid boolean options for " + code);
            return;
        }
        var selected = new HashSet<String>();
        for (JsonNode element : answer) {
            if (!element.isTextual() || !keys.contains(element.textValue()) || !selected.add(element.textValue())) {
                throw new IllegalArgumentException("Invalid demo answer for " + code);
            }
        }
        boolean single = "SINGLE".equals(type);
        if (single && selected.size() != 1) throw new IllegalArgumentException("Invalid single answer for " + code);
        List<String> longest = single
                ? List.of(keys.stream().max(java.util.Comparator.comparingInt(String::length)).orElseThrow())
                : List.copyOf(keys);
        if (JSON.writeValueAsBytes(Map.of("selectedKeys", longest)).length > MAX_ANSWER_REQUEST_BYTES) {
            throw new IllegalArgumentException("Demo answer would exceed the submission size for " + code);
        }
    }

    static Map<String, Integer> apply(Connection connection, Target expected, List<Row> rows) throws SQLException, IOException {
        return apply(connection, expected, rows, false);
    }

    static Map<String, Integer> apply(Connection connection, Target expected, List<Row> rows, boolean formal)
            throws SQLException, IOException {
        verifyTarget(connection, expected);
        verifyTransactionalTables(connection);
        connection.setTransactionIsolation(formal ? Connection.TRANSACTION_REPEATABLE_READ : Connection.TRANSACTION_READ_COMMITTED);
        connection.setAutoCommit(false);
        var chapters = new HashMap<String, Long>();
        var verified = new HashMap<String, Integer>();
        try {
            if (formal) verifyFormalPopulation(connection, rows);
            List<String> courseChapters = formal ? CHAPTERS.keySet().stream().sorted().toList() : DEMO_CHAPTERS;
            for (String code : courseChapters) {
                chapters.put(code, ensureChapter(connection, code, CHAPTERS.get(code)));
            }
            for (Row row : rows) {
                long chapter = chapters.get(row.chapter());
                if (!verifyQuestion(connection, row, chapter)) {
                    write(connection, """
                            INSERT INTO questions (code,knowledge_point_id,question_type,difficulty,stem,options_json,
                                answer_keys_json,explanation,review_status,source_ref,review_ref,revision,created_at,updated_at)
                            VALUES (?,?,?,?,?,?,?,?,'APPROVED',?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                            """, row.code(), chapter, row.type(), row.difficulty(), row.stem(), row.options().toString(), row.answer().toString(),
                            row.explanation(), row.sourceRef(), row.reviewRef(), row.revision());
                    if (!verifyQuestion(connection, row, chapter)) throw new SQLException("Question readback failed: " + row.code());
                }
                verified.merge(formal ? row.chapter() + "/" + row.difficulty() : row.chapter(), 1, Integer::sum);
            }
        } catch (SQLException | IOException | RuntimeException failure) {
            try {
                connection.rollback();
            } catch (SQLException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw failure;
        }
        try {
            connection.commit();
        } catch (SQLException unconfirmed) {
            throw new SQLException("Seed COMMIT result unconfirmed. Inspect the approved instance before retrying.",
                    unconfirmed);
        }
        return Map.copyOf(verified);
    }

    private static void verifyFormalPopulation(Connection connection, List<Row> rows) throws SQLException {
        var expected = new HashSet<String>();
        rows.forEach(row -> expected.add(row.code()));
        try (var query = statement(connection, "SELECT code FROM questions WHERE review_status='APPROVED' FOR SHARE");
             var existing = query.executeQuery()) {
            while (existing.next()) {
                if (!expected.contains(existing.getString(1))) {
                    throw new SQLException("Approved destination contains questions outside the formal batch");
                }
            }
        }
    }

    private static void verifyTarget(Connection connection, Target expected) throws SQLException {
        try (var query = statement(connection, """
                SELECT @@server_uuid, @@datadir, VERSION(), DATABASE(), CURRENT_USER(), CURRENT_ROLE(),
                    @@session.time_zone, @@character_set_connection, @@port
                """); var rs = query.executeQuery()) {
            if (!rs.next() || !expected.uuid().equalsIgnoreCase(rs.getString(1))
                    || !expected.datadir().equals(Path.of(rs.getString(2)).normalize())
                    || !expected.version().equals(rs.getString(3)) || !expected.schema().equals(rs.getString(4))
                    || !expected.account().equals(rs.getString(5)) || !"NONE".equals(rs.getString(6))
                    || !Set.of("+00:00", "UTC").contains(rs.getString(7)) || !"utf8mb4".equals(rs.getString(8))
                    || rs.getInt(9) != CourseDatabaseTarget.PORT) {
                throw new SQLException("Seed import connection failed the authorized target identity check");
            }
        }
    }

    private static void verifyTransactionalTables(Connection connection) throws SQLException {
        try (var query = statement(connection, """
                SELECT COUNT(*) FROM information_schema.TABLES
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN ('knowledge_points','questions')
                  AND TABLE_TYPE='BASE TABLE' AND ENGINE='InnoDB'
                """); var rs = query.executeQuery()) {
            if (!rs.next() || rs.getInt(1) != 2) {
                throw new SQLException("Demo import requires both V1 target tables to be InnoDB base tables");
            }
        }
    }

    private static long ensureChapter(Connection connection, String code, Chapter expected) throws SQLException {
        Long existing = chapterId(connection, code, expected);
        if (existing != null) return existing;
        write(connection, """
                INSERT INTO knowledge_points (code,name,sort_order,enabled,created_at,updated_at)
                VALUES (?,?,?,1,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, code, expected.name(), expected.sortOrder());
        Long created = chapterId(connection, code, expected);
        if (created == null) throw new SQLException("Chapter readback failed: " + code);
        return created;
    }

    private static Long chapterId(Connection connection, String code, Chapter expected) throws SQLException {
        try (var query = statement(connection, "SELECT id,name,sort_order,enabled FROM knowledge_points WHERE code=? FOR SHARE", code);
             var rs = query.executeQuery()) {
            if (!rs.next()) return null;
            if (!expected.name().equals(rs.getString(2)) || expected.sortOrder() != rs.getInt(3) || rs.getInt(4) != 1) {
                throw new SQLException("Existing chapter has different content: " + code);
            }
            return rs.getLong(1);
        }
    }

    private static boolean verifyQuestion(Connection connection, Row row, long chapter) throws SQLException, IOException {
        try (var query = statement(connection, """
                SELECT knowledge_point_id,revision,question_type,difficulty,stem,options_json,answer_keys_json,
                    explanation,review_status,source_ref,review_ref FROM questions WHERE code=? FOR SHARE
                """, row.code()); var rs = query.executeQuery()) {
            if (!rs.next()) return false;
            if (rs.getLong(1) != chapter || rs.getInt(2) != row.revision() || !row.type().equals(rs.getString(3))
                    || !row.difficulty().equals(rs.getString(4)) || !row.stem().equals(rs.getString(5))
                    || !row.options().equals(JSON.readTree(rs.getString(6))) || !row.answer().equals(JSON.readTree(rs.getString(7)))
                    || !row.explanation().equals(rs.getString(8)) || !"APPROVED".equals(rs.getString(9))
                    || !row.sourceRef().equals(rs.getString(10)) || !row.reviewRef().equals(rs.getString(11))) {
                throw new SQLException("Existing question has different content: " + row.code());
            }
            return true;
        }
    }

    private static PreparedStatement statement(Connection connection, String sql, Object... values) throws SQLException {
        PreparedStatement query = connection.prepareStatement(sql);
        try {
            for (int i = 0; i < values.length; i++) query.setObject(i + 1, values[i]);
            return query;
        } catch (SQLException failure) {
            try {
                query.close();
            } catch (SQLException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static void write(Connection connection, String sql, Object... values) throws SQLException {
        try (var query = statement(connection, sql, values)) {
            if (query.executeUpdate() != 1) throw new SQLException("Expected one inserted row");
        }
    }

    private static String text(JsonNode value, String key) {
        String field = value.path(key).textValue();
        if (field == null || field.isBlank()) throw new IllegalArgumentException("Missing seed field " + key);
        return field;
    }

    static String required(Map<String, String> settings, String key) {
        String value = settings.get(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing import configuration " + key);
        return value;
    }

    private record Chapter(String name, int sortOrder) {}
    record Target(String uuid, Path datadir, String version, String account, String schema) {
        Target(String uuid, Path datadir, String version, String account) {
            this(uuid, datadir, version, account, SCHEMA);
        }
    }
    record Row(String chapter, String code, int revision, String type, String difficulty, String stem, JsonNode options, JsonNode answer,
               String explanation, String sourceRef, String reviewRef) {}
}
