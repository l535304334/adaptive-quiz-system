package app.quiz.auth;

import app.quiz.shared.CourseDatabaseTarget;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Properties;
import java.util.regex.Pattern;

@Repository
class MySqlAccounts implements UserAccounts {
    private static final Pattern SCHEMA_URL =
            Pattern.compile("jdbc:mysql://[a-zA-Z0-9.-]+:[0-9]{1,5}/[a-zA-Z0-9_-]+");
    private static final String INSERT = """
            INSERT INTO users (account_code, password_hash, role, status, created_at, updated_at)
            VALUES (?, ?, ?, 'ENABLED', ?, ?)
            """;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    MySqlAccounts(@Value("${QUIZ_AUTH_DB_ENABLED:false}") boolean enabled, Environment environment, Clock clock) {
        this.jdbc = enabled ? new JdbcTemplate(dataSource(environment.getProperty("QUIZ_AUTH_DB_URL"),
                environment.getProperty("QUIZ_AUTH_DB_USER"), environment.getProperty("QUIZ_AUTH_DB_PASSWORD"),
                CourseDatabaseTarget.configured(environment::getProperty))) : null;
        this.clock = clock;
    }

    @Override
    public Optional<UserAccount> findByCode(String accountCode) {
        return queryOne("""
                SELECT id, account_code, role, status, password_hash FROM users WHERE account_code = ?
                """, (row, index) -> new UserAccount(actor(row), row.getString("password_hash")), accountCode);
    }

    @Override
    public Optional<Actor> findActorById(long id) {
        return queryOne("SELECT id, account_code, role, status FROM users WHERE id = ?",
                (row, index) -> actor(row), id);
    }

    @Override
    public Actor insert(String accountCode, String passwordHash, Role role) {
        return jdbc().execute((org.springframework.jdbc.core.ConnectionCallback<Actor>) connection ->
                insert(connection, accountCode, passwordHash, role, utcNow(clock)));
    }

    static Actor insert(Connection connection, String accountCode, String passwordHash, Role role,
                        LocalDateTime now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT, Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, accountCode);
            statement.setString(2, passwordHash);
            statement.setString(3, role.name());
            statement.setObject(4, now);
            statement.setObject(5, now);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Unexpected account insert count");
            }
            try (ResultSet keys = statement.getGeneratedKeys()) {
                if (!keys.next() || keys.getLong(1) <= 0) {
                    throw new SQLException("Missing generated account ID");
                }
                return new Actor(keys.getLong(1), accountCode, role, true);
            }
        }
    }

    static DataSource dataSource(String url, String user, String password) {
        return dataSource(url, user, password, null);
    }

    static DataSource dataSource(String url, String user, String password, CourseDatabaseTarget course) {
        CourseDatabaseTarget.requireUrl(course, url);
        if (url == null || !SCHEMA_URL.matcher(url).matches() || user == null || user.isBlank()
                || password == null || password.isBlank()) {
            throw new IllegalArgumentException("Missing or invalid authentication database configuration");
        }
        Properties properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        properties.setProperty("createDatabaseIfNotExist", "false");
        properties.setProperty("connectionTimeZone", "+00:00");
        properties.setProperty("forceConnectionTimeZoneToSession", "true");
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "5000");
        if (course == null) return new DriverManagerDataSource(url, properties);
        properties.setProperty("autoReconnect", "false");
        properties.setProperty("sslMode", "REQUIRED");
        return new DriverManagerDataSource(url, properties) {
            @Override
            protected Connection getConnectionFromDriver(Properties props) throws SQLException {
                return course.verify(super.getConnectionFromDriver(props));
            }
        };
    }

    static LocalDateTime utcNow(Clock clock) {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object key) {
        return jdbc().query(sql, mapper, key).stream().findFirst();
    }

    private JdbcTemplate jdbc() {
        if (jdbc == null) {
            throw new DataAccessResourceFailureException("Authentication database is not configured");
        }
        return jdbc;
    }

    private static Actor actor(ResultSet row) throws SQLException {
        return new Actor(row.getLong("id"), row.getString("account_code"),
                Role.valueOf(row.getString("role")), "ENABLED".equals(row.getString("status")));
    }
}
