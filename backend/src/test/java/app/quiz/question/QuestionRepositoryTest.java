package app.quiz.question;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class QuestionRepositoryTest {
    @Test
    void writeOptInIsCheckedBeforeConnecting() {
        QuestionRepository.ConnectionSource source = mock(QuestionRepository.ConnectionSource.class);
        var repo = new QuestionRepository(source, false, ReviewCatalog.empty(), Clock.systemUTC());
        assertEquals(QuestionFailure.Kind.FORBIDDEN, assertThrows(QuestionFailure.class, () -> repo.disable(8, 3)).kind);
        verifyNoInteractions(source);
    }

    @Test
    void rejectKnownStaleRevisionBeforeChangingAnyRow() throws Exception {
        Connection connection = mock(Connection.class);
        var question = storedRevision(connection, 4);
        var repo = new QuestionRepository(() -> connection, true, ReviewCatalog.empty(), Clock.systemUTC());
        assertEquals(QuestionFailure.Kind.REVISION_CONFLICT,
                assertThrows(QuestionFailure.class, () -> repo.disable(8, 3)).kind);
        verify(question).executeQuery();
        verify(connection, never()).prepareStatement(startsWith("UPDATE"));
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void ifAnotherWriterWinsRevisionUpdateRollsBackAndDoesNotReportSuccess() throws Exception {
        Connection connection = mock(Connection.class);
        storedRevision(connection, 3);
        var mutation = mock(PreparedStatement.class);
        when(connection.prepareStatement(startsWith("UPDATE questions"))).thenReturn(mutation);
        when(mutation.executeUpdate()).thenReturn(0);
        var repo = new QuestionRepository(() -> connection, true, ReviewCatalog.empty(), Clock.systemUTC());
        assertEquals(QuestionFailure.Kind.REVISION_CONFLICT,
                assertThrows(QuestionFailure.class, () -> repo.disable(8, 3)).kind);
        verify(connection).prepareStatement(contains("WHERE id=? AND revision=?"));
        verify(mutation).setObject(2, 8L);
        verify(mutation).setObject(3, 3);
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void successfulDisableOnlyUpdatesQuestionAndReturnsIncrementedRevision() throws Exception {
        Connection connection = mock(Connection.class);
        storedRevision(connection, 3);
        var mutation = mock(PreparedStatement.class);
        when(connection.prepareStatement(startsWith("UPDATE questions"))).thenReturn(mutation);
        when(mutation.executeUpdate()).thenReturn(1);
        var repo = new QuestionRepository(() -> connection, true, ReviewCatalog.empty(), Clock.systemUTC());

        assertEquals(new QuestionRepository.DisableView("8", 4, "DISABLED"), repo.disable(8, 3));
        verify(connection).prepareStatement(startsWith("UPDATE questions SET review_status='DISABLED',revision=revision+1"));
        verify(connection).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void refusesTamperedReviewFileBeforeAnyDataSourceUse(@TempDir Path temp) throws Exception {
        Path path = temp.resolve("reviewed.json");
        byte[] approvedBytes = """
                {"format":"validated-formal-v1","questions":[
                  {"code":"P06_01","chapterCode":"DS01","revision":2,"type":"TRUE_FALSE","difficulty":"MEDIUM","stem":"Question.",
                   "options":[{"key":"true","text":"True"},{"key":"false","text":"False"}],"answer":false,"explanation":"Rationale.",
                   "sourceRef":"fixture","reviewStatus":"APPROVED","reviewRef":"review-01"}
                ]}""".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(approvedBytes));
        Files.write(path, approvedBytes);
        var environment = new MockEnvironment().withProperty("QUIZ_QUESTION_REVIEW_EXPORT", path.toString())
                .withProperty("QUIZ_QUESTION_REVIEW_SHA256", digest);
        assertTrue(ReviewCatalog.configured(environment).reviewedByReference().containsKey("review-01"));
        Files.writeString(path, "{}");
        assertThrows(IllegalStateException.class, () -> ReviewCatalog.configured(environment));
    }

    private static PreparedStatement storedRevision(Connection connection, int revision) throws Exception {
        var statement = mock(PreparedStatement.class);
        var row = mock(ResultSet.class);
        when(connection.prepareStatement(startsWith("SELECT id,code"))).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(row);
        when(row.next()).thenReturn(true);
        when(row.getInt("revision")).thenReturn(revision);
        when(row.getString("options_json")).thenReturn("[{\"key\":\"true\",\"text\":\"True\"},{\"key\":\"false\",\"text\":\"False\"}]");
        when(row.getString("answer_keys_json")).thenReturn("false");
        when(row.getObject(anyString(), eq(LocalDateTime.class))).thenReturn(LocalDateTime.of(2026, 1, 1, 0, 0));
        return statement;
    }
}
