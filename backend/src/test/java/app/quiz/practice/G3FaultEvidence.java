package app.quiz.practice;

import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

final class G3FaultEvidence {
    static final String DUPLICATE_ATTEMPT_SQL = """
            INSERT INTO answer_attempts (item_id,selected_keys_json,is_correct,outcome_y,
                challenge_c,reward_r,scoring_version,reward_version,model_version_before,
                model_version_after,submitted_at)
            VALUES (?,'["B"]',0,0,0,0,'1','1',0,1,UTC_TIMESTAMP(6))
            """;
    private static final Pattern ATTEMPT_INDEX = Pattern.compile("(?s).* '(?:answer_attempts\\.)?uq_attempt_item'\\s*");
    private static final List<String> ANSWER_WRITES = List.of(
            "INSERT INTO answer_attempts", "INSERT INTO linucb_model_states",
            "UPDATE session_items", "UPDATE practice_sessions");
    private static final long DRIVER_GUARD_NANOS = TimeUnit.MILLISECONDS.toNanos(150);
    private static final long NETWORK_SAMPLE_TOLERANCE_MILLIS = 10;

    private G3FaultEvidence() {}

    enum CleanupStatus { CONFIRMED, UNCONFIRMED, NOT_ATTEMPTED }

    record NetworkTimeoutEvidence(long attemptStartNanos, long timeoutStartNanos, long attemptDeadlineNanos,
                                  long requestedMillis, long maximumMillis, long toleranceMillis) {}

    static void requireAttemptExpiry(List<G3JdbcTrace.Event> events, boolean wallClock) {
        var expiry = only(events, "attempt-budget-expired", "07: 3s budget checkpoint was not reached");
        assertThat(expiry.elapsedNanos()).as("07: attempt clock elapsed at the budget checkpoint")
                .isGreaterThanOrEqualTo(PracticeTransactions.ATTEMPT_NANOS);
        requireWrite(events, expiry, "INSERT INTO command_idempotency");
        if (wallClock) {
            assertThat(expiry.requestedMillis()).as("07: real I/O probe used no logical clock offset").isZero();
            assertThat(events).as("07: a real SQL wait completed on the expiring attempt").anyMatch(event ->
                    sameAttempt(event, expiry) && event.name().equals("server-wait")
                            && event.driverReturned() && event.success() && endedBefore(event, expiry));
        }
        assertThat(events).as("07: no failed JDBC operation may stand in for budget expiry")
                .noneMatch(event -> sameAttempt(event, expiry) && event.driverCalled() && !event.success());
        requireRollback(events, expiry);
    }

    static void requireDuplicateAttempt(List<G3JdbcTrace.Event> events, Throwable failure) {
        var insert = only(events, "duplicate-attempt", "08: the duplicate Attempt INSERT was not executed");
        assertThat(insert.sql()).as("08: duplicate failure must come from the expected SQL")
                .isEqualTo(DUPLICATE_ATTEMPT_SQL);
        assertThat(insert.driverCalled() && !insert.driverReturned() && !insert.success())
                .as("08: the duplicate Attempt INSERT reached and failed inside the JDBC driver").isTrue();
        assertThat(duplicateError(failure) != null)
                .as("08: JDBC exception chain must contain MySQL 1062/23000 on uq_attempt_item").isTrue();
        assertThat(insert.vendorCode()).as("08: traced duplicate INSERT vendor code").isEqualTo(1062);
        assertThat(insert.sqlState()).as("08: traced duplicate INSERT SQLState").isEqualTo("23000");
        assertThat(events).as("08: the successful-key INSERT must not reach the driver")
                .noneMatch(event -> isWrite(event, "INSERT INTO command_idempotency") && event.driverCalled());
        requireRollback(events, insert);
    }

    static SQLException duplicateError(Throwable failure) {
        return (SQLException) findError(failure, error -> error instanceof SQLException sql
                && sql.getErrorCode() == 1062 && "23000".equals(sql.getSQLState())
                && sql.getMessage() != null && ATTEMPT_INDEX.matcher(sql.getMessage()).matches());
    }

    static void requireInFlightTimeout(List<G3JdbcTrace.Event> events, Throwable failure, String waitSql) {
        requireInFlightFault(events, failure, waitSql);
        requireInFlightTiming(events, waitSql);
        requireInFlightCleanup(events, failure, waitSql);
    }

    static void requireInFlightFault(List<G3JdbcTrace.Event> events, Throwable failure, String waitSql) {
        var insert = inFlightInsert(events, waitSql);
        assertThat(insert.driverCalled() && !insert.driverReturned() && !insert.success() && insert.driverElapsedNanos() > 0
                && findError(failure, error -> error instanceof SocketTimeoutException || error instanceof SQLTimeoutException) != null)
                .as("07: expected a real read or statement timeout from inside the budgeted JDBC INSERT").isTrue();
        assertThat(insert.failures()).as("07: trace must retain the complete JDBC timeout exception chain")
                .anyMatch(detail -> detail.type().equals(SocketTimeoutException.class.getName())
                        || detail.type().equals(SQLTimeoutException.class.getName()));
        requireOpenAndWrites(events, insert);
    }

    static void requireInFlightTiming(List<G3JdbcTrace.Event> events, String waitSql) {
        var insert = inFlightInsert(events, waitSql);
        var began = only(events, "attempt-clock-start", "07: production attempt start sample is required");
        assertThat(sameAttempt(began, insert)).as("07: start sample belongs to the faulting attempt").isTrue();
        long elapsed = insert.startNanos() + insert.elapsedNanos() - began.startNanos();
        assertThat(elapsed).as("07: elapsed attempt at the in-flight JDBC timeout")
                .isBetween(PracticeTransactions.ATTEMPT_NANOS - 200_000_000L, PracticeTransactions.ATTEMPT_NANOS);
    }

    static NetworkTimeoutEvidence requireInFlightNetworkGuard(List<G3JdbcTrace.Event> events, String waitSql) {
        var insert = inFlightInsert(events, waitSql);
        var began = only(events, "attempt-clock-start", "07: production attempt start sample is required");
        assertThat(sameAttempt(began, insert)).as("07: start sample belongs to the faulting attempt").isTrue();
        var settings = events.stream().filter(event -> event.name().equals("setNetworkTimeout")
                && sameAttempt(event, insert) && event.driverCalled() && event.driverReturned() && event.success()
                && endedBefore(event, insert)).toList();
        assertThat(settings).as("07: target INSERT requires a successful network timeout setting").isNotEmpty();
        var setting = settings.stream().max((left, right) -> Long.compare(left.startNanos(), right.startNanos()))
                .orElseThrow();
        long deadline = began.startNanos() + PracticeTransactions.ATTEMPT_NANOS;
        long remaining = deadline - setting.startNanos();
        long maximum = TimeUnit.NANOSECONDS.toMillis(remaining - DRIVER_GUARD_NANOS);
        assertThat(setting.requestedMillis()).as("07: final network timeout before the target INSERT is positive")
                .isPositive();
        assertThat(setting.requestedMillis())
                .as("07: final network timeout honors the 150ms guard within the 10ms clock-sampling tolerance")
                .isLessThanOrEqualTo(maximum + NETWORK_SAMPLE_TOLERANCE_MILLIS);
        assertThat(insert.startNanos() + insert.elapsedNanos())
                .as("07: target INSERT returned by the 3s absolute attempt deadline")
                .isLessThanOrEqualTo(deadline);
        return new NetworkTimeoutEvidence(began.startNanos(), setting.startNanos(), deadline,
                setting.requestedMillis(), maximum, NETWORK_SAMPLE_TOLERANCE_MILLIS);
    }

    static CleanupStatus requireInFlightCleanup(List<G3JdbcTrace.Event> events, Throwable failure, String waitSql) {
        var insert = inFlightInsert(events, waitSql);
        var allRollbacks = events.stream().filter(event -> event.name().equals("rollback")).toList();
        assertThat(allRollbacks).as("07: rollback must belong to the faulting physical connection")
                .allMatch(event -> sameAttempt(event, insert));
        var rollbacks = allRollbacks.stream().filter(event -> sameAttempt(event, insert)).toList();
        boolean communicationFailure = communicationFailure(failure);
        CleanupStatus status;
        if (communicationFailure) {
            assertThat(rollbacks).as("07: communication failure must not call rollback").isEmpty();
            status = CleanupStatus.NOT_ATTEMPTED;
        } else {
            assertThat(findError(failure, SQLTimeoutException.class::isInstance))
                    .as("07: rollback cleanup requires a pure statement timeout").isNotNull();
            assertThat(rollbacks.size()).as("07: pure statement timeout permits at most one rollback")
                    .isLessThanOrEqualTo(1);
            if (rollbacks.isEmpty()) {
                requireCleanupBudgetUnavailable(events, insert);
                status = CleanupStatus.NOT_ATTEMPTED;
            } else {
                var rollback = rollbacks.get(0);
                assertThat(rollback.driverCalled()).as("07: rollback event must enter the JDBC driver").isTrue();
                assertThat(endedBefore(insert, rollback))
                        .as("07: rollback starts only after the target INSERT driver failure returned").isTrue();
                status = rollback.success() && rollback.driverReturned()
                        ? CleanupStatus.CONFIRMED : CleanupStatus.UNCONFIRMED;
                if (status == CleanupStatus.UNCONFIRMED) {
                    assertThat(!rollback.success() && !rollback.driverReturned())
                            .as("07: unconfirmed rollback must be an exceptional driver return").isTrue();
                    assertThat(rollback.failures()).as("07: unconfirmed rollback requires its JDBC exception chain")
                            .isNotEmpty();
                }
            }
        }
        var close = only(events, "close", "07: physical connection must be closed after the in-flight timeout");
        boolean cleanupEnded = rollbacks.isEmpty() ? endedBefore(insert, close) : endedBefore(rollbacks.get(0), close);
        assertThat(sameAttempt(close, insert) && cleanupEnded && close.driverReturned() && close.success())
                .as("07: the faulting connection closed after the timing failure").isTrue();
        assertNoCommit(events);
        return status;
    }

    private static void requireCleanupBudgetUnavailable(List<G3JdbcTrace.Event> events, G3JdbcTrace.Event insert) {
        var admission = only(events, "request-admission",
                "07: skipped rollback requires independent request-deadline evidence");
        assertThat(admission.requestId() == insert.requestId() && admission.startNanos() <= insert.startNanos()
                && admission.elapsedNanos() > 0 && admission.requestedMillis() == 0)
                .as("07: request admission must provide an unshifted deadline for the faulting request").isTrue();
        long requestDeadline = admission.startNanos() + admission.elapsedNanos();
        long available = requestDeadline - insert.startNanos() - insert.elapsedNanos()
                - PracticeTransactions.RESPONSE_RESERVE_NANOS;
        assertThat(available).as("07: rollback may be skipped only when its guarded cleanup budget is unavailable")
                .isLessThanOrEqualTo(DRIVER_GUARD_NANOS);
    }

    private static G3JdbcTrace.Event inFlightInsert(List<G3JdbcTrace.Event> events, String waitSql) {
        var timed = events.stream().filter(event -> isWrite(event, "INSERT INTO command_idempotency")
                && event.sql().endsWith(waitSql + "\n")).toList();
        assertThat(timed).as("07: the budgeted successful-key INSERT with the server wait was executed").hasSize(1);
        return timed.get(0);
    }

    private static boolean communicationFailure(Throwable failure) {
        return findError(failure, error -> error instanceof SocketTimeoutException
                || error instanceof SQLException sql && sql.getSQLState() != null
                && sql.getSQLState().startsWith("08")) != null;
    }

    private static Throwable findError(Throwable failure, Predicate<Throwable> matches) {
        var pending = new ArrayDeque<Throwable>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        if (failure != null) {
            pending.add(failure);
        }
        while (!pending.isEmpty()) {
            var error = pending.removeFirst();
            if (!seen.add(error)) {
                continue;
            }
            if (matches.test(error)) {
                return error;
            }
            if (error instanceof SQLException sql && sql.getNextException() != null) {
                pending.add(sql.getNextException());
            }
            if (error.getCause() != null) {
                pending.add(error.getCause());
            }
        }
        return null;
    }

    private static void requireRollback(List<G3JdbcTrace.Event> events, G3JdbcTrace.Event fault) {
        requireOpenAndWrites(events, fault);
        var rollback = only(events, "rollback", "fault probe requires exactly one successful rollback");
        long faultEnd = fault.name().equals("duplicate-attempt") ? fault.elapsedNanos() : 0;
        assertThat(sameAttempt(rollback, fault) && rollback.success() && rollback.driverReturned()
                && rollback.startNanos() - fault.startNanos() >= faultEnd)
                .as("successful rollback on the faulting transaction after the failure").isTrue();
        assertNoCommit(events);
    }

    private static void requireOpenAndWrites(List<G3JdbcTrace.Event> events, G3JdbcTrace.Event fault) {
        var open = only(events, "open", "fault probe must have exactly one transaction attempt");
        assertThat(open.success() && open.connectionId() > 0 && sameAttempt(open, fault) && endedBefore(open, fault))
                .as("fault must be recorded on the opened physical transaction connection").isTrue();
        for (var sql : ANSWER_WRITES) {
            requireWrite(events, fault, sql);
        }
    }

    private static void assertNoCommit(List<G3JdbcTrace.Event> events) {
        assertThat(events).as("failed transaction must never call COMMIT").noneMatch(e -> e.name().equals("commit"));
    }

    private static void requireWrite(List<G3JdbcTrace.Event> events, G3JdbcTrace.Event fault, String sql) {
        assertThat(events).as("successful JDBC write before fault: %s", sql).anyMatch(event ->
                sameAttempt(event, fault) && isWrite(event, sql) && event.success()
                        && event.driverReturned() && endedBefore(event, fault));
    }

    private static G3JdbcTrace.Event only(List<G3JdbcTrace.Event> events, String operation, String message) {
        var matches = events.stream().filter(event -> event.name().equals(operation)).toList();
        assertThat(matches).as(message).hasSize(1);
        return matches.get(0);
    }

    private static boolean sameAttempt(G3JdbcTrace.Event first, G3JdbcTrace.Event second) {
        return first.requestId() == second.requestId() && first.attempt() == second.attempt()
                && first.connectionId() == second.connectionId();
    }

    private static boolean endedBefore(G3JdbcTrace.Event first, G3JdbcTrace.Event second) {
        return second.startNanos() - first.startNanos() >= first.elapsedNanos();
    }

    private static boolean isWrite(G3JdbcTrace.Event event, String sql) {
        return event.name().equals("executeUpdate") && event.sql() != null && event.sql().startsWith(sql);
    }
}
