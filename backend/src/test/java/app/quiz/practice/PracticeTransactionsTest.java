package app.quiz.practice;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.ArgumentCaptor;

import java.net.SocketTimeoutException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.*;

class PracticeTransactionsTest {
    private final AtomicLong now = new AtomicLong();
    private final List<Long> sleeps = new ArrayList<>();

    @Test
    void retriesOnlyAfterRollbackAndUsesFreshConnections() throws Exception {
        Connection first = mock(Connection.class);
        Connection second = mock(Connection.class);
        Connection third = mock(Connection.class);
        PracticeTransactions.OpenConnection source = mock(PracticeTransactions.OpenConnection.class);
        when(source.get()).thenReturn(first, second, third);
        PracticeTransactions tx = runner(source);
        String result = tx.run(PracticeTransactions.REQUEST_NANOS, false, (connection, budget) -> {
            if (connection != third) {
                throw new SQLException("deadlock", "40001", 1213);
            }
            return "ok";
        });
        assertThat(result).isEqualTo("ok");
        InOrder order = inOrder(source, first, second, third);
        order.verify(source).get();
        order.verify(first).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        order.verify(first).rollback();
        order.verify(first).close();
        order.verify(source).get();
        order.verify(second).rollback();
        order.verify(second).close();
        order.verify(source).get();
        order.verify(third).commit();
        assertThat(sleeps).containsExactly(75L, 125L);
    }

    @Test
    void lockTimeoutRollsBackAndDoesNotRetry() throws Exception {
        Connection connection = mock(Connection.class);
        PracticeTransactions.OpenConnection source = mock(PracticeTransactions.OpenConnection.class);
        when(source.get()).thenReturn(connection);
        var error = catchThrowable(() -> runner(source).run(PracticeTransactions.REQUEST_NANOS, false, (c, b) -> {
            throw new SQLException("lock timeout", "HY000", 1205);
        }));
        assertCode(error, "INTERNAL_ERROR");
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(source).get();
        assertThat(sleeps).isEmpty();
    }

    @Test
    void commitDisconnectLeavesOutcomeUnknownAndNeverRetries() throws Exception {
        Connection connection = mock(Connection.class);
        PracticeTransactions.OpenConnection source = mock(PracticeTransactions.OpenConnection.class);
        when(source.get()).thenReturn(connection);
        doThrow(new SQLException("disconnect", "08S01")).when(connection).commit();
        var error = catchThrowable(() -> runner(source).run(PracticeTransactions.REQUEST_NANOS, false, (c, b) -> "done"));
        assertCode(error, "COMMAND_OUTCOME_UNKNOWN");
        verify(connection).commit();
        verify(connection, never()).rollback();
        verify(connection).close();
        verify(source).get();
        assertThat(sleeps).isEmpty();
    }

    @Test
    void connectionFailureDuringRecoveryDoesNotClaimOriginalCommandFailed() throws Exception {
        var source = mock(PracticeTransactions.OpenConnection.class);
        when(source.get()).thenThrow(new SQLException("connect", "08001"));
        var error = catchThrowable(() -> runner(source).run(PracticeTransactions.REQUEST_NANOS, false, (c, b) -> "done"));
        assertCode(error, "COMMAND_OUTCOME_UNKNOWN");
        verify(source).get();
        assertThat(sleeps).isEmpty();
    }

    @Test
    void deadlockWithUnconfirmedRollbackDoesNotRetry() throws Exception {
        Connection connection = mock(Connection.class);
        PracticeTransactions.OpenConnection source = mock(PracticeTransactions.OpenConnection.class);
        var deadlock = new SQLException("deadlock", "40001", 1213);
        var rollback = new SQLException("closed", "08003");
        when(source.get()).thenReturn(connection);
        doThrow(rollback).when(connection).rollback();
        var error = catchThrowable(() -> runner(source).run(PracticeTransactions.REQUEST_NANOS, false, (c, b) -> {
            throw deadlock;
        }));
        assertCode(error, "INTERNAL_ERROR");
        assertThat(error).hasCause(deadlock).hasSuppressedException(rollback);
        verify(source, times(1)).get();
        verify(connection, times(1)).rollback();
        verify(connection, times(1)).close();
        verify(connection, never()).commit();
        assertThat(sleeps).isEmpty();
    }

    @Test
    void deadlockWithConfirmedRollbackAndCloseFailureDoesNotRetry() throws Exception {
        Connection connection = mock(Connection.class);
        PracticeTransactions.OpenConnection source = mock(PracticeTransactions.OpenConnection.class);
        var deadlock = new SQLException("deadlock", "40001", 1213);
        var close = new SQLException("close failed", "08S01");
        when(source.get()).thenReturn(connection);
        doThrow(close).when(connection).close();

        var error = catchThrowable(() -> runner(source).run(PracticeTransactions.REQUEST_NANOS, false, (c, b) -> {
            throw deadlock;
        }));

        assertCode(error, "COMMAND_RETRYABLE");
        assertThat(error).hasCause(deadlock).hasSuppressedException(close);
        verify(source, times(1)).get();
        verify(connection, times(1)).rollback();
        verify(connection, times(1)).close();
        verify(connection, never()).commit();
        assertThat(sleeps).isEmpty();
    }

    @Test
    void expiredAttemptUsesIndependentGuardedCleanupBudget() throws Exception {
        Connection connection = mock(Connection.class);
        var failure = new SQLException("business failure", "HY000");

        var error = catchThrowable(() -> runner(() -> connection).run(PracticeTransactions.REQUEST_NANOS, false,
                (c, b) -> {
                    now.set(PracticeTransactions.ATTEMPT_NANOS);
                    throw failure;
                }));

        assertCode(error, "INTERNAL_ERROR");
        assertThat(error).hasCause(failure);
        var timeouts = ArgumentCaptor.forClass(Integer.class);
        verify(connection, atLeastOnce()).setNetworkTimeout(any(), timeouts.capture());
        assertThat(timeouts.getAllValues()).contains(2_850).endsWith(850);
        verify(connection).rollback();
    }

    @Test
    void cleanupDoesNotStartWhenRequestReserveConsumesTheRemainingTime() throws Exception {
        Connection connection = mock(Connection.class);
        long deadline = PracticeTransactions.ATTEMPT_NANOS + PracticeTransactions.RESPONSE_RESERVE_NANOS;

        var error = catchThrowable(() -> runner(() -> connection).run(deadline, false, (c, b) -> {
            now.set(PracticeTransactions.ATTEMPT_NANOS);
            throw new SQLException("late failure", "HY000");
        }));

        assertCode(error, "INTERNAL_ERROR");
        verify(connection, never()).rollback();
        verify(connection).close();
    }

    @Test
    void driverGuardRejectsAnUnrepresentableRelativeTimeoutInsteadOfUsingZero() throws Exception {
        Connection connection = mock(Connection.class);
        var budget = new PracticeTransactions.Budget(now::get, TimeUnit.MILLISECONDS.toNanos(150));

        var error = catchThrowable(() -> budget.limit(connection));

        assertCode(error, "INTERNAL_ERROR");
        verify(connection, never()).setNetworkTimeout(any(), anyInt());
    }

    @Test
    void communicationTimeoutSkipsRollbackAndClosesTheFaultingConnection() throws Exception {
        Connection connection = mock(Connection.class);
        var failure = new SQLException("read timed out", "08S01", new SocketTimeoutException("timed out"));

        var error = catchThrowable(() -> runner(() -> connection).run(PracticeTransactions.REQUEST_NANOS, false,
                (c, b) -> { throw failure; }));

        assertCode(error, "INTERNAL_ERROR");
        assertThat(error).hasCause(failure);
        verify(connection, never()).rollback();
        verify(connection).close();
    }

    @Test
    void statementTimeoutWithUsableProtocolAttemptsOneRollback() throws Exception {
        Connection connection = mock(Connection.class);
        var failure = new SQLTimeoutException("statement timed out", "HYT00");

        var error = catchThrowable(() -> runner(() -> connection).run(PracticeTransactions.REQUEST_NANOS, false,
                (c, b) -> { throw failure; }));

        assertCode(error, "INTERNAL_ERROR");
        assertThat(error).hasCause(failure);
        verify(connection).rollback();
    }

    @Test
    void rollback08007KeepsTheBusinessFailurePrimaryAndNeverRetriesCleanup() throws Exception {
        Connection connection = mock(Connection.class);
        var business = new SQLException("business failure", "HY000");
        var rollback = new SQLException("transaction resolution unknown", "08007");
        doThrow(rollback).when(connection).rollback();

        var error = catchThrowable(() -> runner(() -> connection).run(PracticeTransactions.REQUEST_NANOS, false,
                (c, b) -> { throw business; }));

        assertCode(error, "INTERNAL_ERROR");
        assertThat(error).hasCause(business).hasSuppressedException(rollback);
        verify(connection).rollback();
    }

    @Test
    void rollbackTimeoutKeepsTheBusinessFailurePrimaryAndAttemptsCleanupOnce() throws Exception {
        Connection connection = mock(Connection.class);
        var business = new SQLException("business failure", "HY000");
        var rollback = new SQLTimeoutException("rollback timed out", "HYT00");
        doThrow(rollback).when(connection).rollback();

        var error = catchThrowable(() -> runner(() -> connection).run(PracticeTransactions.REQUEST_NANOS, false,
                (c, b) -> { throw business; }));

        assertCode(error, "INTERNAL_ERROR");
        assertThat(error).hasCause(business).hasSuppressedException(rollback);
        verify(connection).rollback();
        verify(connection).close();
    }

    @Test
    void closeFailureIsSecondaryToTheBusinessFailure() throws Exception {
        Connection connection = mock(Connection.class);
        var business = new SQLException("business failure", "HY000");
        var close = new SQLException("close failed", "08S01");
        doThrow(close).when(connection).close();

        var error = catchThrowable(() -> runner(() -> connection).run(PracticeTransactions.REQUEST_NANOS, false,
                (c, b) -> { throw business; }));

        assertCode(error, "INTERNAL_ERROR");
        assertThat(error).hasCause(business).hasSuppressedException(close);
        verify(connection).rollback();
        verify(connection).close();
    }

    @Test
    void interruptedThreadDoesNotStartNetworkCleanupAndKeepsInterruptStatus() throws Exception {
        Connection connection = mock(Connection.class);
        try {
            var error = catchThrowable(() -> runner(() -> connection).run(PracticeTransactions.REQUEST_NANOS, false,
                    (c, b) -> {
                        Thread.currentThread().interrupt();
                        throw new SQLException("interrupted work", "HY000");
                    }));

            assertCode(error, "INTERNAL_ERROR");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify(connection, never()).rollback();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void expiryBeforeCommitRollsBackEvenIfWorkReturned() throws Exception {
        Connection connection = mock(Connection.class);
        var error = catchThrowable(() -> runner(() -> connection).run(PracticeTransactions.REQUEST_NANOS, false, (c, b) -> {
            now.set(PracticeTransactions.ATTEMPT_NANOS);
            return "late";
        }));
        assertCode(error, "INTERNAL_ERROR");
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void doesNotSleepOrRetryWhenRemainingBudgetCannotFitAttempt() throws Exception {
        Connection connection = mock(Connection.class);
        long deadline = PracticeTransactions.ATTEMPT_NANOS + PracticeTransactions.RESPONSE_RESERVE_NANOS
                + TimeUnit.MILLISECONDS.toNanos(50);
        var error = catchThrowable(() -> runner(() -> connection).run(deadline, false, (c, b) -> {
            throw new SQLException("deadlock", "40001", 1213);
        }));
        assertCode(error, "COMMAND_RETRYABLE");
        verify(connection).rollback();
        assertThat(sleeps).isEmpty();
    }

    @Test
    void exhausted1213ReturnsRetryableAfterThreeAttempts() throws Exception {
        Connection connection = mock(Connection.class);
        PracticeTransactions.OpenConnection source = mock(PracticeTransactions.OpenConnection.class);
        when(source.get()).thenReturn(connection);
        var error = catchThrowable(() -> runner(source).run(PracticeTransactions.REQUEST_NANOS, false, (c, b) -> {
            throw new SQLException("deadlock", "40001", 1213);
        }));
        assertCode(error, "COMMAND_RETRYABLE");
        verify(source, times(3)).get();
        verify(connection, times(3)).rollback();
        assertThat(sleeps).containsExactly(75L, 125L);
    }

    @Test
    void readOnlyRecoveryUsesRepeatableReadAndDoesNotCommit() throws Exception {
        Connection connection = mock(Connection.class);
        int result = runner(() -> connection).run(PracticeTransactions.REQUEST_NANOS, true, (c, b) -> 42);
        assertThat(result).isEqualTo(42);
        InOrder order = inOrder(connection);
        order.verify(connection).setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        order.verify(connection).setReadOnly(true);
        order.verify(connection).setAutoCommit(false);
        order.verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void unrelatedAttemptsCanRunOnIndependentConnections() throws Exception {
        Connection first = mock(Connection.class);
        Connection second = mock(Connection.class);
        var firstEntered = new CountDownLatch(1);
        var secondFinished = new CountDownLatch(1);
        var source = mock(PracticeTransactions.OpenConnection.class);
        when(source.get()).thenReturn(first, second);
        var runner = runner(source);
        var threads = Executors.newFixedThreadPool(2);
        try {
            var a = threads.submit(() -> runner.run(PracticeTransactions.REQUEST_NANOS, false, (c, b) -> {
                assertThat(c).isSameAs(first);
                firstEntered.countDown();
                await(secondFinished);
                return 1;
            }));
            await(firstEntered);
            var secondResult = threads.submit(() -> runner.run(PracticeTransactions.REQUEST_NANOS, false, (c, b) -> {
                assertThat(c).isSameAs(second);
                return 2;
            }));
            assertThat(secondResult.get(4, TimeUnit.SECONDS)).isEqualTo(2);
            verify(second).commit();
            verify(first, never()).commit();
            secondFinished.countDown();
            assertThat(a.get(4, TimeUnit.SECONDS)).isEqualTo(1);
            verify(first).commit();
        } finally {
            secondFinished.countDown();
            threads.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(4, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private PracticeTransactions runner(PracticeTransactions.OpenConnection open) {
        return new PracticeTransactions(open, now::get, () -> 25, millis -> {
            sleeps.add(millis);
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
        });
    }

    private void assertCode(Throwable error, String code) {
        assertThat(error).isInstanceOfSatisfying(PracticeFailure.class, failure -> assertThat(failure.code).isEqualTo(code));
    }
}
