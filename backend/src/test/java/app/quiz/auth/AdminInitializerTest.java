package app.quiz.auth;

import app.quiz.shared.CourseDatabaseTarget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AdminInitializerTest {
    private static final String ACCOUNT = "test_admin";
    private static final String PASSWORD = "fixture-only-password";
    private static final String HASH = "fixture-hash";

    private final DataSource source = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final Statement query = mock(Statement.class);
    private final ResultSet lock = mock(ResultSet.class);
    private final ResultSet existing = mock(ResultSet.class);
    private final ResultSet keys = mock(ResultSet.class);
    private final PreparedStatement insert = mock(PreparedStatement.class);
    private final PasswordEncoder passwords = mock(PasswordEncoder.class);
    private final AdminInitializer initializer = new AdminInitializer(source, passwords,
            Clock.fixed(Instant.parse("2026-11-14T00:00:00Z"), ZoneOffset.UTC));

    @BeforeEach
    void setup() throws SQLException {
        when(source.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(query);
        when(connection.getAutoCommit()).thenReturn(true);
        when(query.executeQuery(contains("GET_LOCK"))).thenReturn(lock);
        when(lock.next()).thenReturn(true);
        when(lock.getInt(1)).thenReturn(1);
        when(query.executeQuery(contains("SELECT 1 FROM users"))).thenReturn(existing);
        when(query.executeQuery(contains("RELEASE_LOCK"))).thenReturn(mock(ResultSet.class));
        when(passwords.encode(PASSWORD)).thenReturn(HASH);
    }

    @Test
    void formalBootstrapNeedsItsOwnExplicitEnablement() {
        String uuid = "10000000-1000-1000-1000-100000000001";
        var formal = new CourseDatabaseTarget(uuid, CourseDatabaseTarget.FORMAL_SCHEMA);
        var m2 = new CourseDatabaseTarget(uuid, CourseDatabaseTarget.M2_SCHEMA);
        var formalSetting = Map.of("QUIZ_FORMAL_ADMIN_INIT_ALLOWED", "true");
        var m2Setting = Map.of("QUIZ_M2_ADMIN_INIT_ALLOWED", "true");
        assertThatThrownBy(() -> AdminInitializer.requireCourseApproval(formal, m2Setting::get))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("QUIZ_FORMAL_ADMIN_INIT_ALLOWED");
        assertThatThrownBy(() -> AdminInitializer.requireCourseApproval(m2, formalSetting::get))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("QUIZ_M2_ADMIN_INIT_ALLOWED");
        assertThatThrownBy(() -> AdminInitializer.requireCourseApproval(new CourseDatabaseTarget(uuid), formalSetting::get))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("does not permit");
        AdminInitializer.requireCourseApproval(formal, formalSetting::get);
        AdminInitializer.requireCourseApproval(m2, m2Setting::get);
    }

    @Test
    void acquiresLockBeforeCheckingAndCommitsBeforeReleasing() throws SQLException {
        when(connection.prepareStatement(contains("INSERT INTO users"), eq(Statement.RETURN_GENERATED_KEYS)))
                .thenReturn(insert);
        when(insert.executeUpdate()).thenReturn(1);
        when(insert.getGeneratedKeys()).thenReturn(keys);
        when(keys.next()).thenReturn(true);
        when(keys.getLong(1)).thenReturn(7L);

        initializer.initialize(ACCOUNT, PASSWORD);

        var order = inOrder(query, connection, insert);
        order.verify(query).executeQuery(contains("GET_LOCK"));
        order.verify(connection).setAutoCommit(false);
        order.verify(query).executeQuery(contains("SELECT 1 FROM users"));
        order.verify(insert).setString(2, HASH);
        order.verify(insert).setString(3, "ADMIN");
        order.verify(insert).executeUpdate();
        order.verify(connection).commit();
        order.verify(query).executeQuery(contains("RELEASE_LOCK"));
        verify(source, times(1)).getConnection();
    }

    @Test
    void refusesAnExistingAdministratorAndReleasesTheLock() throws SQLException {
        when(existing.next()).thenReturn(true);

        assertThatThrownBy(() -> initializer.initialize(ACCOUNT, PASSWORD))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("already exists");
        verify(connection, never()).prepareStatement(anyString(), anyInt());
        verify(connection, never()).commit();
        var order = inOrder(connection, query);
        order.verify(connection).rollback();
        order.verify(query).executeQuery(contains("RELEASE_LOCK"));
    }

    @Test
    void doesNotCheckOrWriteWhenAnotherInitializerOwnsTheLock() throws SQLException {
        when(lock.getInt(1)).thenReturn(0);

        assertThatThrownBy(() -> initializer.initialize(ACCOUNT, PASSWORD))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("lock");
        verify(connection, never()).setAutoCommit(false);
        verify(query, never()).executeQuery(contains("FROM users"));
        verify(query, never()).executeQuery(contains("RELEASE_LOCK"));
    }

    @Test
    void rollsBackAConflictingAccountInsertBeforeReleasingTheLock() throws SQLException {
        when(connection.prepareStatement(contains("INSERT INTO users"), eq(Statement.RETURN_GENERATED_KEYS)))
                .thenReturn(insert);
        when(insert.executeUpdate()).thenThrow(new SQLException("synthetic duplicate", "23000", 1062));

        assertThatThrownBy(() -> initializer.initialize(ACCOUNT, PASSWORD)).isInstanceOf(SQLException.class);
        var order = inOrder(connection, query);
        order.verify(connection).rollback();
        order.verify(query).executeQuery(contains("RELEASE_LOCK"));
        verify(connection, never()).commit();
    }

    @Test
    void invalidInputDoesNotOpenAConnection() throws SQLException {
        assertThatThrownBy(() -> initializer.initialize("Invalid", PASSWORD))
                .isInstanceOf(IllegalArgumentException.class);
        verify(source, never()).getConnection();
    }
}
