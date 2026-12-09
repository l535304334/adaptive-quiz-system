package app.quiz.practice;

import app.quiz.auth.Actor;
import app.quiz.auth.Role;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PracticeLearningQueriesTest {
    private static final Actor OWNER = new Actor(3, "learner", Role.LEARNER, true);
    private static final long DEADLINE = PracticeTransactions.REQUEST_NANOS;
    private static final String PUBLIC_SNAPSHOT = """
            {"schemaVersion":1,"type":"SINGLE","difficulty":"MEDIUM","chapterCode":"DS01",
             "stem":"Public question","options":[{"key":"A","text":"A"},{"key":"B","text":"B"}],
             "gradingSnapshot":{"explanation":"PRIVATE-QUESTION-MARKER"}}
            """;
    private static final String FEEDBACK = """
            {"itemId":"12","attemptId":"18","selectedKeys":["A"],"isCorrect":false,"correctKeys":["B"],
             "explanation":"Own prior feedback","submittedAt":"2026-11-30T01:00:01Z",
             "progress":{"sessionId":"42","status":"ACTIVE","targetCount":2,"completedCount":1},
             "internalMatrix":[[1,2]]}
            """;

    private final Connection connection = mock(Connection.class);
    private final Queue<PreparedStatement> prepared = new ArrayDeque<>();
    private final List<String> sql = new ArrayList<>();
    private final ObjectMapper mapper = new ObjectMapper();
    private final PracticeLearningQueries queries = new PracticeLearningQueries(
            new PracticeTransactions(() -> connection, () -> 0L, () -> 0, ignored -> {}), mapper);

    @BeforeEach
    void setup() throws SQLException {
        when(connection.prepareStatement(anyString(), eq(Statement.NO_GENERATED_KEYS))).thenAnswer(call -> {
            sql.add(call.getArgument(0, String.class));
            return prepared.remove();
        });
    }

    @Test
    void crossOwnerSessionReturnsNotFoundWithoutLookingUpItems() throws Exception {
        account();
        PreparedStatement session = result(0).statement();
        assertThatThrownBy(() -> queries.history(OWNER, 99L, 1, 20, DEADLINE))
                .isInstanceOfSatisfying(PracticeFailure.class, failure -> assertThat(failure.status()).isEqualTo(404));
        assertThat(sql).hasSize(2);
        assertThat(sql.get(1)).contains("WHERE user_id=? AND id=?");
        verify(session).setObject(1, OWNER.id());
        verify(session).setObject(2, 99L);
        verify(connection).rollback();
    }

    @Test
    void ownHistoryUsesReadOnlySnapshotAndHidesFeedbackForPendingItem() throws Exception {
        account();
        JdbcResult total = result(1);
        when(total.rows().getLong(1)).thenReturn(2L);
        JdbcResult page = result(2);
        recordedRows(page.rows(), "ISSUED", "ANSWERED");
        var data = queries.history(OWNER, null, 1, 2, DEADLINE);
        assertThat(data.total()).isEqualTo(2);
        assertThat(data.items()).hasSize(2);
        assertThat(data.items().get(0).feedback()).isNull();
        assertThat(data.items().get(1).feedback().correctKeys()).containsExactly("B");
        assertThat(data.items().get(1).feedback().progress().completedCount()).isEqualTo(1);
        assertThat(mapper.writeValueAsString(data)).doesNotContain("PRIVATE-QUESTION-MARKER", "internalMatrix");
        verify(page.rows(), times(1)).getString("response_body_json");
        verify(page.statement()).setObject(1, OWNER.id());
        verify(page.statement()).setObject(2, 2);
        verify(page.statement()).setObject(3, 0L);
        assertThat(sql.get(2)).contains("WHERE s.user_id=?", "i.status='ANSWERED'", "a.id IS NOT NULL")
                .doesNotContain("grading_snapshot", "recommendation_snapshot");
        verify(connection).setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        verify(connection).setReadOnly(true);
        verify(connection, never()).commit();
    }

    @Test
    void wrongLedgerBindingFailsClosed() throws Exception {
        account();
        JdbcResult total = result(1);
        when(total.rows().getLong(1)).thenReturn(1L);
        JdbcResult page = result(1);
        recordedRows(page.rows(), "ANSWERED");
        when(page.rows().getString("response_body_json")).thenReturn(FEEDBACK.replace("\"attemptId\":\"18\"", "\"attemptId\":\"19\""));
        assertThatThrownBy(() -> queries.history(OWNER, null, 1, 20, DEADLINE))
                .isInstanceOfSatisfying(PracticeFailure.class, failure -> assertThat(failure.code()).isEqualTo("INTERNAL_ERROR"));
    }

    @Test
    void mistakesRankByAttemptBeforeFilteringCorrectnessAndOnlyReadOwnerHistory() throws Exception {
        account();
        JdbcResult total = result(1);
        when(total.rows().getLong(1)).thenReturn(1L);
        JdbcResult page = result(1);
        recordedRows(page.rows(), "ANSWERED");
        var data = queries.mistakes(OWNER, 1, 20, DEADLINE);
        assertThat(data.items()).singleElement().satisfies(item -> {
            assertThat(item.itemId()).isEqualTo("12");
            assertThat(item.feedback().isCorrect()).isFalse();
        });
        assertThat(sql.get(1)).contains("PARTITION BY i.question_id ORDER BY a.submitted_at DESC,a.id DESC",
                "WHERE s.user_id=? AND i.status='ANSWERED'", "WHERE attempt_rank=1 AND is_correct=0");
        verify(total.statement()).setObject(1, OWNER.id());
        verify(page.statement()).setObject(1, OWNER.id());
    }

    @Test
    void chapterStatsPreservesSkippedAndEmptyChaptersWhileComputingOnlyEffectiveAccuracy() throws Exception {
        account();
        JdbcResult counts = result(2);
        ResultSet rows = counts.rows();
        when(rows.getLong(1)).thenReturn(1L, 2L);
        when(rows.getLong(2)).thenReturn(2L, 0L);
        when(rows.getLong(3)).thenReturn(1L, 0L);
        when(rows.getLong(4)).thenReturn(3L, 0L);
        when(rows.getLong(5)).thenReturn(2L, 0L);
        when(rows.getLong(6)).thenReturn(1L, 0L);
        var stats = queries.chapterStats(OWNER, DEADLINE);
        assertThat(stats.get(0)).satisfies(chapter -> {
            assertThat(chapter.rawAccuracy()).isEqualTo(0.5);
            assertThat(chapter.effectiveAttempts()).isEqualTo(2);
            assertThat(chapter.skippedCount()).isEqualTo(1);
        });
        assertThat(stats.get(1).rawAccuracy()).isNull();
        assertThat(sql.get(1)).contains("COUNT(a.id) AS attempts", "i.status='ANSWERED'",
                "s.user_id=?", "i.status='SKIPPED'");
        verify(counts.statement()).setObject(1, OWNER.id());
    }

    @Test
    void disabledOrWrongRoleCannotReachJdbcConnection() {
        assertThatThrownBy(() -> queries.chapterStats(new Actor(3, "learner", Role.LEARNER, false), DEADLINE))
                .isInstanceOfSatisfying(PracticeFailure.class, failure -> assertThat(failure.status()).isEqualTo(401));
        assertThatThrownBy(() -> queries.chapterStats(new Actor(3, "admin", Role.ADMIN, true), DEADLINE))
                .isInstanceOfSatisfying(PracticeFailure.class, failure -> assertThat(failure.status()).isEqualTo(403));
        verifyNoInteractions(connection);
    }

    private void account() throws SQLException {
        ResultSet account = result(1).rows();
        when(account.getString(1)).thenReturn("LEARNER");
        when(account.getString(2)).thenReturn("ENABLED");
    }

    private static void recordedRows(ResultSet rows, String firstStatus, String... otherStatuses) throws SQLException {
        when(rows.getString("status")).thenReturn(firstStatus, otherStatuses);
        when(rows.getLong("item_id")).thenReturn(12L);
        when(rows.getLong("session_id")).thenReturn(42L);
        when(rows.getLong("question_id")).thenReturn(5L);
        when(rows.getInt("question_revision")).thenReturn(1);
        when(rows.getString("mode")).thenReturn("SMART");
        when(rows.getString("public_snapshot")).thenReturn(PUBLIC_SNAPSHOT);
        when(rows.getObject("issued_at", LocalDateTime.class)).thenReturn(LocalDateTime.of(2026, 11, 30, 1, 0));
        when(rows.getLong("attempt_id")).thenReturn(18L);
        when(rows.getString("response_body_json")).thenReturn(FEEDBACK);
    }

    private JdbcResult result(int count) throws SQLException {
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        if (count == 0) {
            when(rows.next()).thenReturn(false);
        } else if (count == 1) {
            when(rows.next()).thenReturn(true, false);
        } else if (count == 2) {
            when(rows.next()).thenReturn(true, true, false);
        } else {
            throw new IllegalArgumentException("fixture supports up to two rows");
        }
        when(statement.getConnection()).thenReturn(connection);
        when(statement.executeQuery()).thenReturn(rows);
        prepared.add(statement);
        return new JdbcResult(statement, rows);
    }

    private record JdbcResult(PreparedStatement statement, ResultSet rows) {}
}
