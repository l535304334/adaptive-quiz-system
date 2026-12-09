package app.quiz;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class DbConnectivityIT {
    @Test
    void connectsToTheConfiguredMysqlTestDatabaseWithReadOnlyQueries() {
        String url = requiredEnvironment("QUIZ_DB_URL");
        validateUrl(url);
        Properties properties = new Properties();
        properties.setProperty("user", requiredEnvironment("QUIZ_DB_USER"));
        properties.setProperty("password", requiredEnvironment("QUIZ_DB_PASSWORD"));
        properties.setProperty("createDatabaseIfNotExist", "false");
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "5000");
        properties.setProperty("connectionTimeZone", "+00:00");
        properties.setProperty("forceConnectionTimeZoneToSession", "true");
        String expectedVersion = requiredEnvironment("QUIZ_DB_EXPECTED_VERSION");

        try (Connection connection = DriverManager.getConnection(url, properties);
             Statement statement = connection.createStatement()) {
            try (ResultSet row = statement.executeQuery("SELECT 1")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(1);
            }
            try (ResultSet row = statement.executeQuery("""
                    SELECT VERSION(), DATABASE(), @@session.character_set_connection,
                           @@session.time_zone
                    """)) {
                assertThat(row.next()).isTrue();
                String version = row.getString(1);
                assertThat(version).matches("8\\.\\d+\\.\\d+(?:[-+].+)?");
                assertThat(version.toLowerCase(Locale.ROOT)).doesNotContain("mariadb");
                assertThat(version.split("[-+]", 2)[0]).isEqualTo(expectedVersion);
                assertThat(row.getString(2) != null).as("JDBC selects an existing test schema").isTrue();
                assertThat(row.getString(3)).isEqualTo("utf8mb4");
                assertThat(row.getString(4)).isIn("+00:00", "UTC");
                System.out.printf("MySQL %s, connection charset utf8mb4, session time zone UTC%n", expectedVersion);
            }
        } catch (SQLException failure) {
            throw new AssertionError("MySQL read-only check failed (SQLState=%s, vendorCode=%d)"
                    .formatted(failure.getSQLState(), failure.getErrorCode()));
        }
    }

    private static void validateUrl(String url) {
        if (!url.matches("jdbc:mysql://[a-zA-Z0-9.-]+:[0-9]{1,5}/[a-zA-Z0-9_-]+")) {
            throw new AssertionError("QUIZ_DB_URL must name a single MySQL host, port and existing test schema without options");
        }
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new AssertionError("Missing test configuration: " + name);
        }
        return value;
    }
}
