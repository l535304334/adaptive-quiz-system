package app.quiz.shared;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CourseDatabaseTargetTest {
    private static final String UUID = "10000000-1000-1000-1000-100000000001";
    private static final String LEGACY = "jdbc:mysql://127.0.0.1:3306/quiz_training_test";

    @Test
    void courseProfileRequiresIdentityAndExactEndpoint() {
        assertThatThrownBy(() -> CourseDatabaseTarget.configured(Map.of("QUIZ_DB_PROFILE", "course-m1")::get))
                .isInstanceOf(IllegalStateException.class);
        var target = CourseDatabaseTarget.configured(Map.of("QUIZ_DB_PROFILE", "course-m1",
                "QUIZ_COURSE_DB_EXPECTED_UUID", UUID)::get);
        assertThatThrownBy(() -> CourseDatabaseTarget.requireUrl(target, LEGACY))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> CourseDatabaseTarget.requireUrl(target, CourseDatabaseTarget.URL + "?autoReconnect=true"))
                .isInstanceOf(IllegalStateException.class);
        CourseDatabaseTarget.requireUrl(target, CourseDatabaseTarget.URL);
    }

    @Test
    void courseSettingsCannotSelectLegacyImplicitly() {
        assertThatThrownBy(() -> CourseDatabaseTarget.configured(Map.of("QUIZ_COURSE_DB_EXPECTED_UUID", UUID)::get))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> CourseDatabaseTarget.requireUrl(null, CourseDatabaseTarget.URL))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> CourseDatabaseTarget.requireUrl(null, "jdbc:mysql://localhost:03307/QUIZ_COURSE_M1"))
                .isInstanceOf(IllegalStateException.class);
        CourseDatabaseTarget.requireUrl(null, LEGACY);
    }

    @Test
    void m2UsesOnlyItsOwnSchemaOnThePinnedCourseInstance() throws Exception {
        String m2 = "jdbc:mysql://127.0.0.1:3307/quiz_course_m2";
        var target = CourseDatabaseTarget.configured(Map.of("QUIZ_DB_PROFILE", "course-m2",
                "QUIZ_COURSE_DB_EXPECTED_UUID", UUID)::get);
        CourseDatabaseTarget.requireUrl(target, m2);
        assertThatThrownBy(() -> CourseDatabaseTarget.requireUrl(target, CourseDatabaseTarget.URL))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> CourseDatabaseTarget.requireUrl(target, LEGACY))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> CourseDatabaseTarget.requireUrl(null, "jdbc:mysql://localhost:03307/QUIZ_COURSE_M2"))
                .isInstanceOf(IllegalStateException.class);
        var wrongSchema = connection(UUID, "quiz_course_m1", 3307);
        assertThatThrownBy(() -> target.verify(wrongSchema)).isInstanceOf(SQLException.class);
        verify(wrongSchema).close();
        var approved = connection(UUID, "quiz_course_m2", 3307);
        assertThat(target.verify(approved)).isSameAs(approved);
    }

    @Test
    void formalProfileRequiresAnExplicitIdentityAndRejectsOtherSchemas() throws Exception {
        String formal = "jdbc:mysql://127.0.0.1:3307/quiz_course_formal";
        String verification = formal + "_verify";
        assertThatThrownBy(() -> CourseDatabaseTarget.configured(Map.of("QUIZ_DB_PROFILE", "course-formal")::get))
                .isInstanceOf(IllegalStateException.class);
        var target = CourseDatabaseTarget.configured(Map.of("QUIZ_DB_PROFILE", "course-formal",
                "QUIZ_COURSE_DB_EXPECTED_UUID", UUID)::get);
        assertThat(target.jdbcUrl()).isEqualTo(formal);
        for (String rejected : new String[]{LEGACY, CourseDatabaseTarget.URL, verification, formal + "?autoReconnect=true"}) {
            assertThatThrownBy(() -> CourseDatabaseTarget.requireUrl(target, rejected))
                    .isInstanceOf(IllegalStateException.class);
        }
        for (String restricted : new String[]{formal, verification, "jdbc:mysql://localhost:03307/QUIZ_COURSE_FORMAL"}) {
            assertThatThrownBy(() -> CourseDatabaseTarget.requireUrl(null, restricted))
                    .isInstanceOf(IllegalStateException.class);
        }
        var approved = connection(UUID, "quiz_course_formal", 3307);
        assertThat(target.verify(approved)).isSameAs(approved);
        var wrong = connection(UUID, "quiz_course_formal_verify", 3307);
        assertThatThrownBy(() -> target.verify(wrong)).isInstanceOf(SQLException.class);
        verify(wrong).close();
    }

    @Test
    void physicalConnectionWithWrongInstanceOrSchemaClosesBeforeUse() throws Exception {
        var target = new CourseDatabaseTarget(UUID);
        for (Connection connection : new Connection[]{
                connection("10000000-1000-1000-1000-100000000002", "quiz_course_m1", 3307),
                connection(UUID, "quiz_training_test", 3307),
                connection(UUID, "quiz_course_m1", 3306)}) {
            assertThatThrownBy(() -> target.verify(connection))
                    .isInstanceOf(SQLException.class).hasMessageContaining("identity");
            verify(connection).close();
        }
        Connection approved = connection(UUID, "quiz_course_m1", 3307);
        assertThat(target.verify(approved)).isSameAs(approved);
        verify(approved, never()).close();
    }

    private static Connection connection(String uuid, String schema, int port) throws SQLException {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet row = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(row);
        when(row.next()).thenReturn(true);
        when(row.getString(1)).thenReturn(uuid);
        when(row.getString(2)).thenReturn(schema);
        when(row.getInt(3)).thenReturn(port);
        return connection;
    }
}
