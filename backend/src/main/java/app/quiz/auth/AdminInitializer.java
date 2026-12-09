package app.quiz.auth;

import app.quiz.shared.CourseDatabaseTarget;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.function.Function;

public final class AdminInitializer {
    private static final String LOCK_NAME = "CONCAT('quiz.admin:', LEFT(SHA2(LOWER(DATABASE()), 256), 48))";

    private final DataSource source;
    private final PasswordEncoder passwords;
    private final Clock clock;

    AdminInitializer(DataSource source, PasswordEncoder passwords, Clock clock) {
        this.source = source;
        this.passwords = passwords;
        this.clock = clock;
    }

    void initialize(String accountCode, String password) throws SQLException {
        if (!AccountRules.validCode(accountCode) || !AccountRules.validPassword(password)) {
            throw new IllegalArgumentException("Invalid administrator account configuration");
        }
        String hash = passwords.encode(password);
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            if (!connection.getAutoCommit()) {
                throw new IllegalStateException("Initializer requires a dedicated connection");
            }
            try (ResultSet result = statement.executeQuery("SELECT GET_LOCK(" + LOCK_NAME + ", 5)")) {
                if (!result.next() || result.getInt(1) != 1) {
                    throw new IllegalStateException("Could not acquire administrator initialization lock");
                }
            }

            connection.setAutoCommit(false);
            try {
                try (ResultSet existing = statement.executeQuery("SELECT 1 FROM users WHERE role = 'ADMIN' LIMIT 1")) {
                    if (existing.next()) {
                        throw new IllegalStateException("Administrator already exists");
                    }
                }
                MySqlAccounts.insert(connection, accountCode, hash, Role.ADMIN, MySqlAccounts.utcNow(clock));
                connection.commit();
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                    release(statement);
                } catch (SQLException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
            release(statement);
        }
    }

    private static void release(Statement statement) throws SQLException {
        try (ResultSet ignored = statement.executeQuery("SELECT RELEASE_LOCK(" + LOCK_NAME + ")")) {
            // Closing the dedicated connection also releases its named lock.
        }
    }

    static void requireCourseApproval(CourseDatabaseTarget course, Function<String, String> setting) {
        if (course == null) return;
        String key = switch (course.schema()) {
            case CourseDatabaseTarget.M2_SCHEMA -> "QUIZ_M2_ADMIN_INIT_ALLOWED";
            case CourseDatabaseTarget.FORMAL_SCHEMA -> "QUIZ_FORMAL_ADMIN_INIT_ALLOWED";
            default -> throw new IllegalStateException("This course does not permit administrator initialization");
        };
        if (!"true".equals(setting.apply(key))) {
            throw new IllegalStateException("Course administrator initialization requires " + key);
        }
    }

    public static void main(String[] args) {
        if (args.length != 0 || !"true".equals(System.getenv("QUIZ_ADMIN_INIT_ENABLED"))) {
            System.err.println("Administrator initialization requires explicit local enablement and no arguments.");
            System.exit(2);
        }
        try {
            CourseDatabaseTarget course = CourseDatabaseTarget.configured(System::getenv);
            requireCourseApproval(course, System::getenv);
            DataSource source = MySqlAccounts.dataSource(System.getenv("QUIZ_AUTH_DB_URL"),
                    System.getenv("QUIZ_AUTH_DB_USER"), System.getenv("QUIZ_AUTH_DB_PASSWORD"), course);
            new AdminInitializer(source, new BCryptPasswordEncoder(12), Clock.systemUTC()).initialize(
                    System.getenv("QUIZ_ADMIN_ACCOUNT_CODE"), System.getenv("QUIZ_ADMIN_PASSWORD"));
            System.out.println("Administrator initialized.");
        } catch (SQLException failure) {
            System.err.println("Administrator initialization database operation failed. Verify state before retrying.");
            System.exit(1);
        } catch (IllegalArgumentException | IllegalStateException failure) {
            System.err.println(failure.getMessage());
            System.exit(1);
        }
    }
}
