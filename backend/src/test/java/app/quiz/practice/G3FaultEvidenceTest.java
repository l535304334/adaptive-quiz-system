package app.quiz.practice;

import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;

class G3FaultEvidenceTest {
    private static final long SECOND = 1_000_000_000L;
    private static final long MILLISECOND = 1_000_000L;

    @Test
    void early500AndRollbackDoNotProveAttemptExpiry() {
        assertThatThrownBy(() -> G3FaultEvidence.requireAttemptExpiry(early500(), false))
                .isInstanceOf(AssertionError.class).hasMessageContaining("budget checkpoint");
    }

    @Test
    void expiredBudgetRequiresConfirmedRollbackAfterTheBusinessWrites() {
        var events = writes();
        events.add(event("executeUpdate", "INSERT INTO command_idempotency", 5, true, 0, null));
        events.add(event("attempt-budget-expired", null, 3 * SECOND, true, 0, null));
        events.add(event("rollback", null, 3 * SECOND + 1, true, 0, null));
        G3FaultEvidence.requireAttemptExpiry(events, false);

        events.remove(events.size() - 1);
        assertThatThrownBy(() -> G3FaultEvidence.requireAttemptExpiry(events, false))
                .isInstanceOf(AssertionError.class).hasMessageContaining("successful rollback");
    }

    @Test
    void ordinary500CannotStandInForDuplicateAttempt() {
        assertThatThrownBy(() -> G3FaultEvidence.requireDuplicateAttempt(early500(), null))
                .isInstanceOf(AssertionError.class).hasMessageContaining("duplicate Attempt INSERT");
    }

    @Test
    void rejectsWrongVendorSqlStateAndConstraint() {
        for (var error : List.of(
                new SQLException("Duplicate entry '7' for key 'answer_attempts.uq_attempt_item'", "23000", 1205),
                new SQLException("Duplicate entry '7' for key 'answer_attempts.uq_attempt_item'", "HY000", 1062),
                new SQLException("Duplicate entry '7' for key 'answer_attempts.uq_other'", "23000", 1062))) {
            assertThatThrownBy(() -> G3FaultEvidence.requireDuplicateAttempt(duplicateEvents(), error))
                    .isInstanceOf(AssertionError.class).hasMessageContaining("1062/23000 on uq_attempt_item");
        }
    }

    @Test
    void finds1062InCauseAndNextExceptionAndRequiresRollbackOnItsConnection() {
        var actual = new SQLException("Duplicate entry '7' for key 'answer_attempts.uq_attempt_item'", "23000", 1062);
        var wrapper = new SQLException("driver wrapper", new SQLException("intermediate"));
        ((SQLException) wrapper.getCause()).setNextException(actual);
        var events = duplicateEvents();
        G3FaultEvidence.requireDuplicateAttempt(events, wrapper);

        events.set(events.size() - 1, new G3JdbcTrace.Event("rollback", null, 1, 1, 99,
                6, 1, 1, 0, 0, null, true, true, true, 0));
        assertThatThrownBy(() -> G3FaultEvidence.requireDuplicateAttempt(events, wrapper))
                .isInstanceOf(AssertionError.class).hasMessageContaining("successful rollback");
    }

    @Test
    void inFlightProbeRequiresADriverTimeoutCauseAndRejectsOrdinaryCommunicationsFailure() {
        String waitSql = "SELECT ?,? FROM DUAL WHERE SLEEP(5) = 0";
        var events = writes();
        events.add(new G3JdbcTrace.Event("executeUpdate", "INSERT INTO command_idempotency\n" + waitSql + "\n",
                1, 1, 37, 5, 3 * SECOND - 5, 3 * SECOND - 5, 0, 0, "08S01",
                false, true, false, 0, List.of(new G3JdbcTrace.FailureDetail(
                SocketTimeoutException.class.getName(), 0, null))));
        events.add(event("close", null, 3 * SECOND, true, 0, null));
        events.add(event("attempt-clock-start", null, 0, true, 0, null));
        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightTimeout(events, new SQLException("lost", "08S01"), waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("read or statement timeout");
        var timeout = new SQLException("timed out", "08S01", new SocketTimeoutException());
        G3FaultEvidence.requireInFlightTimeout(events, timeout, waitSql);
        events.set(5, new G3JdbcTrace.Event("executeUpdate", "INSERT INTO command_idempotency\n" + waitSql + "\n",
                1, 1, 37, 5, 3 * SECOND, 3 * SECOND, 0, 0, "08S01", false, true, false, 0,
                List.of(new G3JdbcTrace.FailureDetail(SocketTimeoutException.class.getName(), 0, null))));
        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightTimeout(events, timeout, waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("elapsed attempt");
    }

    @Test
    void inFlightProbeRejectsMissingRollbackWithoutACommunicationFailureReason() {
        String waitSql = "SELECT ?,? FROM DUAL WHERE SLEEP(5) = 0";
        var events = writes();
        events.add(new G3JdbcTrace.Event("executeUpdate", "INSERT INTO command_idempotency\n" + waitSql + "\n",
                1, 1, 37, 5, 3 * SECOND - 5, 3 * SECOND - 5, 0, 0, "HYT00",
                false, true, false, 0, List.of(new G3JdbcTrace.FailureDetail(
                SQLTimeoutException.class.getName(), 0, "HYT00"))));
        events.add(event("close", null, 3 * SECOND, true, 0, null));
        events.add(event("attempt-clock-start", null, 0, true, 0, null));

        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightTimeout(
                events, new SQLTimeoutException("statement timeout", "HYT00"), waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("request-deadline evidence");
    }

    @Test
    void inFlightCleanupDistinguishesAllThreeStates() {
        String waitSql = "SELECT ?,? FROM DUAL WHERE SLEEP(5) = 0";
        var socketTimeout = new SQLException("read timed out", "08S01", new SocketTimeoutException("timed out"));
        var statementTimeout = new SQLTimeoutException("statement timeout", "HYT00");

        var notAttempted = inFlightEvents(waitSql, SocketTimeoutException.class, "08S01");
        assertThat(G3FaultEvidence.requireInFlightCleanup(notAttempted, socketTimeout, waitSql))
                .isEqualTo(G3FaultEvidence.CleanupStatus.NOT_ATTEMPTED);

        var confirmed = inFlightEvents(waitSql, SQLTimeoutException.class, "HYT00");
        confirmed.add(event("rollback", null, 3 * SECOND + 1, true, 0, null));
        replace(confirmed, "close", event("close", null, 3 * SECOND + 3, true, 0, null));
        assertThat(G3FaultEvidence.requireInFlightCleanup(confirmed, statementTimeout, waitSql))
                .isEqualTo(G3FaultEvidence.CleanupStatus.CONFIRMED);

        var unconfirmed = inFlightEvents(waitSql, SQLTimeoutException.class, "HYT00");
        unconfirmed.add(new G3JdbcTrace.Event("rollback", null, 1, 1, 37,
                3 * SECOND + 1, 1, 1, 850, 0, "08007", false, true, false, 0,
                List.of(new G3JdbcTrace.FailureDetail(SQLException.class.getName(), 0, "08007"))));
        replace(unconfirmed, "close", event("close", null, 3 * SECOND + 3, true, 0, null));
        assertThat(G3FaultEvidence.requireInFlightCleanup(unconfirmed, statementTimeout, waitSql))
                .isEqualTo(G3FaultEvidence.CleanupStatus.UNCONFIRMED);
    }

    @Test
    void communicationFailureForbidsRollbackAndAcceptsOnlyNotAttempted() {
        String waitSql = "SELECT ?,? FROM DUAL WHERE SLEEP(5) = 0";
        var socketTimeout = new SQLException("read timed out", "HY000", new SocketTimeoutException("timed out"));
        var socketEvents = inFlightEvents(waitSql, SocketTimeoutException.class, "HY000");
        socketEvents.add(event("rollback", null, 3 * SECOND - 2, true, 0, null));
        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightCleanup(socketEvents, socketTimeout, waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("must not call rollback");

        var linkFailure = new SQLException("communications link failure", "08S01");
        var linkEvents = inFlightEvents(waitSql, SQLException.class, "08S01");
        assertThat(G3FaultEvidence.requireInFlightCleanup(linkEvents, linkFailure, waitSql))
                .isEqualTo(G3FaultEvidence.CleanupStatus.NOT_ATTEMPTED);
    }

    @Test
    void inFlightCleanupRejectsTwoRollbacks() {
        String waitSql = "SELECT ?,? FROM DUAL WHERE SLEEP(5) = 0";
        var statementTimeout = new SQLTimeoutException("statement timeout", "HYT00");
        var events = inFlightEvents(waitSql, SQLTimeoutException.class, "HYT00");
        events.add(event("rollback", null, 3 * SECOND + 1, true, 0, null));
        events.add(event("rollback", null, 3 * SECOND + 3, true, 0, null));

        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightCleanup(events, statementTimeout, waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("at most one rollback");
    }

    @Test
    void inFlightCleanupRequiresInsertRollbackCloseOrderAndDeadlineEvidence() {
        String waitSql = "SELECT ?,? FROM DUAL WHERE SLEEP(5) = 0";
        var timeout = new SQLTimeoutException("statement timeout", "HYT00");

        var earlyRollback = inFlightEvents(waitSql, SQLTimeoutException.class, "HYT00");
        earlyRollback.add(event("rollback", null, 3 * SECOND - 2, true, 0, null));
        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightCleanup(earlyRollback, timeout, waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("after the target INSERT");

        var ordered = inFlightEvents(waitSql, SQLTimeoutException.class, "HYT00");
        ordered.add(event("rollback", null, 3 * SECOND + 1, true, 0, null));
        replace(ordered, "close", event("close", null, 3 * SECOND + 3, true, 0, null));
        assertThat(G3FaultEvidence.requireInFlightCleanup(ordered, timeout, waitSql))
                .isEqualTo(G3FaultEvidence.CleanupStatus.CONFIRMED);

        var earlyClose = inFlightEvents(waitSql, SQLTimeoutException.class, "HYT00");
        earlyClose.add(new G3JdbcTrace.Event("rollback", null, 1, 1, 37,
                3 * SECOND + 1, 5, 5, 850, 0, null, true, true, true, 0));
        replace(earlyClose, "close", event("close", null, 3 * SECOND + 3, true, 0, null));
        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightCleanup(earlyClose, timeout, waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("closed after");

        var unavailable = inFlightEvents(waitSql, SQLTimeoutException.class, "HYT00");
        addAdmission(unavailable, 150 * MILLISECOND);
        assertThat(G3FaultEvidence.requireInFlightCleanup(unavailable, timeout, waitSql))
                .isEqualTo(G3FaultEvidence.CleanupStatus.NOT_ATTEMPTED);

        var available = inFlightEvents(waitSql, SQLTimeoutException.class, "HYT00");
        addAdmission(available, 151 * MILLISECOND);
        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightCleanup(available, timeout, waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("budget is unavailable");
    }

    @Test
    void inFlightNetworkGuardUsesTheFinalSettingAndEnforcesTheAbsoluteDeadline() {
        String waitSql = "SELECT ?,? FROM DUAL WHERE SLEEP(5) = 0";

        var guarded = guardedEvents(waitSql, 2_849, 1, 37, 3 * SECOND - 5);
        var evidence = G3FaultEvidence.requireInFlightNetworkGuard(guarded, waitSql);
        assertThat(evidence).satisfies(value -> {
            assertThat(value.attemptStartNanos()).isZero();
            assertThat(value.timeoutStartNanos()).isEqualTo(1);
            assertThat(value.attemptDeadlineNanos()).isEqualTo(3 * SECOND);
            assertThat(value.requestedMillis()).isEqualTo(2_849);
            assertThat(value.maximumMillis()).isEqualTo(2_849);
            assertThat(value.toleranceMillis()).isEqualTo(10);
        });

        assertGuardRejected(guardedEvents(waitSql, 2_999, 1, 37, 3 * SECOND - 5), waitSql, "150ms guard");
        var staleThenOld = guardedEvents(waitSql, 2_849, 1, 37, 3 * SECOND - 5);
        staleThenOld.add(networkTimeout(3, 2_984, 1, 37));
        assertGuardRejected(staleThenOld, waitSql, "150ms guard");
        assertGuardRejected(guardedEvents(waitSql, 0, 1, 37, 3 * SECOND - 5), waitSql, "positive");
        assertGuardRejected(guardedEvents(waitSql, 2_849, 2, 37, 3 * SECOND - 5), waitSql, "requires");
        assertGuardRejected(guardedEvents(waitSql, 2_849, 1, 99, 3 * SECOND - 5), waitSql, "requires");
        assertGuardRejected(guardedEvents(waitSql, 2_849, 1, 37, 3 * SECOND), waitSql, "absolute");
    }

    @Test
    void inFlightCleanupRejectsCloseFailureCommitAndWrongRollbackConnection() {
        String waitSql = "SELECT ?,? FROM DUAL WHERE SLEEP(5) = 0";
        var timeout = new SQLException("read timed out", "08S01", new SocketTimeoutException("timed out"));

        var closeFailure = inFlightEvents(waitSql, SocketTimeoutException.class, "08S01");
        replace(closeFailure, "close", new G3JdbcTrace.Event("close", null, 1, 1, 37,
                3 * SECOND, 1, 1, 0, 0, "08S01", false, true, false, 0,
                List.of(new G3JdbcTrace.FailureDetail(SQLException.class.getName(), 0, "08S01"))));
        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightCleanup(closeFailure, timeout, waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("connection closed");

        var committed = inFlightEvents(waitSql, SocketTimeoutException.class, "08S01");
        committed.add(event("commit", null, 3 * SECOND - 1, true, 0, null));
        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightCleanup(committed, timeout, waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("never call COMMIT");

        var wrongConnection = inFlightEvents(waitSql, SocketTimeoutException.class, "08S01");
        wrongConnection.add(new G3JdbcTrace.Event("rollback", null, 1, 1, 99,
                3 * SECOND - 2, 1, 1, 850, 0, null, true, true, true, 0));
        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightCleanup(wrongConnection, timeout, waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("physical connection");
    }

    @Test
    void inFlightFaultRejectsMissingExceptionChainAndWrongSql() {
        String waitSql = "SELECT ?,? FROM DUAL WHERE SLEEP(5) = 0";
        var timeout = new SQLException("read timed out", "08S01", new SocketTimeoutException("timed out"));
        var missingChain = inFlightEvents(waitSql, SocketTimeoutException.class, "08S01");
        var insert = missingChain.get(5);
        missingChain.set(5, new G3JdbcTrace.Event(insert.name(), insert.sql(), insert.requestId(), insert.attempt(),
                insert.connectionId(), insert.startNanos(), insert.elapsedNanos(), insert.driverElapsedNanos(),
                insert.requestedMillis(), insert.vendorCode(), insert.sqlState(), insert.success(), insert.driverCalled(),
                insert.driverReturned(), insert.httpStatus()));
        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightFault(missingChain, timeout, waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("exception chain");

        var wrongSql = inFlightEvents(waitSql, SocketTimeoutException.class, "08S01");
        var wrong = wrongSql.get(5);
        wrongSql.set(5, new G3JdbcTrace.Event(wrong.name(), "INSERT INTO other_table\n" + waitSql + "\n",
                wrong.requestId(), wrong.attempt(), wrong.connectionId(), wrong.startNanos(), wrong.elapsedNanos(),
                wrong.driverElapsedNanos(), wrong.requestedMillis(), wrong.vendorCode(), wrong.sqlState(),
                wrong.success(), wrong.driverCalled(), wrong.driverReturned(), wrong.httpStatus(), wrong.failures()));
        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightFault(wrongSql, timeout, waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining("successful-key INSERT");
    }

    private static List<G3JdbcTrace.Event> early500() {
        return List.of(event("open", null, 0, true, 0, null),
                event("rollback", null, 1, true, 0, null),
                new G3JdbcTrace.Event("http", null, 1, 1, -1, 0, 2, 0, 0, 0, null,
                        true, false, false, 500));
    }

    private static ArrayList<G3JdbcTrace.Event> duplicateEvents() {
        var events = writes();
        events.add(event("duplicate-attempt", G3FaultEvidence.DUPLICATE_ATTEMPT_SQL, 5, false, 1062, "23000"));
        events.add(event("rollback", null, 6, true, 0, null));
        return events;
    }

    private static ArrayList<G3JdbcTrace.Event> writes() {
        return new ArrayList<>(List.of(
                event("open", null, 0, true, 0, null),
                event("executeUpdate", "INSERT INTO answer_attempts", 1, true, 0, null),
                event("executeUpdate", "INSERT INTO linucb_model_states", 2, true, 0, null),
                event("executeUpdate", "UPDATE session_items", 3, true, 0, null),
                event("executeUpdate", "UPDATE practice_sessions", 4, true, 0, null)));
    }

    private static ArrayList<G3JdbcTrace.Event> inFlightEvents(
            String waitSql, Class<? extends Throwable> failureType, String state) {
        var events = writes();
        events.add(new G3JdbcTrace.Event("executeUpdate", "INSERT INTO command_idempotency\n" + waitSql + "\n",
                1, 1, 37, 5, 3 * SECOND - 5, 3 * SECOND - 5, 2_850, 0, state,
                false, true, false, 0,
                List.of(new G3JdbcTrace.FailureDetail(failureType.getName(), 0, state))));
        events.add(event("close", null, 3 * SECOND, true, 0, null));
        events.add(event("attempt-clock-start", null, 0, true, 0, null));
        return events;
    }

    private static ArrayList<G3JdbcTrace.Event> guardedEvents(
            String waitSql, long requestedMillis, int attempt, long connection, long insertElapsed) {
        var events = inFlightEvents(waitSql, SocketTimeoutException.class, "08S01");
        var insert = events.get(5);
        events.set(5, new G3JdbcTrace.Event(insert.name(), insert.sql(), insert.requestId(), insert.attempt(),
                insert.connectionId(), insert.startNanos(), insertElapsed, insertElapsed, insert.requestedMillis(),
                insert.vendorCode(), insert.sqlState(), insert.success(), insert.driverCalled(), insert.driverReturned(),
                insert.httpStatus(), insert.failures()));
        events.add(networkTimeout(1, requestedMillis, attempt, connection));
        return events;
    }

    private static G3JdbcTrace.Event networkTimeout(long at, long requestedMillis, int attempt, long connection) {
        return new G3JdbcTrace.Event("setNetworkTimeout", null, 1, attempt, connection,
                at, 1, 1, requestedMillis, 0, null, true, true, true, 0);
    }

    private static void addAdmission(ArrayList<G3JdbcTrace.Event> events, long cleanupAvailableNanos) {
        events.add(new G3JdbcTrace.Event("request-admission", null, 1, 0, -1, 0,
                3 * SECOND + 200 * MILLISECOND + cleanupAvailableNanos, 0, 0,
                0, null, true, false, false, 0));
    }

    private static void assertGuardRejected(List<G3JdbcTrace.Event> events, String waitSql, String message) {
        assertThatThrownBy(() -> G3FaultEvidence.requireInFlightNetworkGuard(events, waitSql))
                .isInstanceOf(AssertionError.class).hasMessageContaining(message);
    }

    private static void replace(ArrayList<G3JdbcTrace.Event> events, String name, G3JdbcTrace.Event replacement) {
        for (int index = 0; index < events.size(); index++) {
            if (events.get(index).name().equals(name)) {
                events.set(index, replacement);
                return;
            }
        }
        throw new AssertionError("missing event " + name);
    }

    private static G3JdbcTrace.Event event(String name, String sql, long at, boolean success, int vendor, String state) {
        boolean budget = name.equals("attempt-budget-expired");
        return new G3JdbcTrace.Event(name, sql, 1, 1, 37, at, budget ? at : 1, budget ? 0 : 1, 0,
                vendor, state, success, !budget, !budget && success, 0);
    }
}
