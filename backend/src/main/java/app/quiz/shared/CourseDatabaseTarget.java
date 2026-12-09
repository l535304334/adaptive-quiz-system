package app.quiz.shared;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Course-only JDBC target. Connection identity is checked before business SQL. */
public record CourseDatabaseTarget(String uuid, String schema) {
    public static final String PROFILE = "course-m1";
    public static final String M2_PROFILE = "course-m2";
    public static final String FORMAL_PROFILE = "course-formal";
    public static final int PORT = 3307;
    public static final String SCHEMA = "quiz_course_m1";
    public static final String M2_SCHEMA = "quiz_course_m2";
    public static final String FORMAL_SCHEMA = "quiz_course_formal";
    public static final String URL = "jdbc:mysql://127.0.0.1:" + PORT + "/" + SCHEMA;
    private static final Pattern UUID = Pattern.compile("(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private static final Pattern COURSE_SCHEMA = Pattern.compile("(?i).*/quiz_course_(?:m[12]|formal(?:_verify)?)(?:[?;].*)?");

    public CourseDatabaseTarget(String uuid) {
        this(uuid, SCHEMA);
    }

    public CourseDatabaseTarget {
        if (uuid == null || !UUID.matcher(uuid).matches()) {
            throw new IllegalStateException("Course JDBC requires a verified instance UUID");
        }
        if (!SCHEMA.equals(schema) && !M2_SCHEMA.equals(schema) && !FORMAL_SCHEMA.equals(schema)) {
            throw new IllegalStateException("Unsupported course JDBC schema");
        }
    }

    public String jdbcUrl() {
        return "jdbc:mysql://127.0.0.1:" + PORT + "/" + schema;
    }

    public static CourseDatabaseTarget configured(Function<String, String> setting) {
        String profile = setting.apply("QUIZ_DB_PROFILE");
        String uuid = setting.apply("QUIZ_COURSE_DB_EXPECTED_UUID");
        if (PROFILE.equals(profile)) return new CourseDatabaseTarget(uuid);
        if (M2_PROFILE.equals(profile)) return new CourseDatabaseTarget(uuid, M2_SCHEMA);
        if (FORMAL_PROFILE.equals(profile)) return new CourseDatabaseTarget(uuid, FORMAL_SCHEMA);
        if (profile != null || uuid != null) throw new IllegalStateException("Invalid or incomplete course JDBC profile");
        return null;
    }

    public static void requireUrl(CourseDatabaseTarget course, String url) {
        boolean allowed = course == null ? url == null || !COURSE_SCHEMA.matcher(url).matches() : course.jdbcUrl().equals(url);
        if (!allowed) {
            throw new IllegalStateException("Course JDBC profile requires the exact authorized endpoint");
        }
    }

    public Connection verify(Connection connection) throws SQLException {
        try (var stmt = connection.createStatement();
             var row = stmt.executeQuery("SELECT @@server_uuid, DATABASE(), @@port")) {
            if (!row.next() || !uuid.equalsIgnoreCase(row.getString(1)) || !schema.equals(row.getString(2))
                    || row.getInt(3) != PORT) {
                throw new SQLException("Course JDBC instance identity mismatch");
            }
            return connection;
        } catch (SQLException | RuntimeException failure) {
            try {
                connection.close();
            } catch (SQLException close) {
                failure.addSuppressed(close);
            }
            throw failure;
        }
    }
}
