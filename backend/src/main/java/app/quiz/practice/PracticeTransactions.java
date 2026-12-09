package app.quiz.practice;

import app.quiz.shared.CourseDatabaseTarget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.SocketTimeoutException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

@Component
@ConditionalOnProperty(name = "QUIZ_PRACTICE_DB_ENABLED", havingValue = "true")
class PracticeTransactions {
    static final long REQUEST_NANOS = TimeUnit.SECONDS.toNanos(20);
    static final long ATTEMPT_NANOS = TimeUnit.SECONDS.toNanos(3);
    static final long RESPONSE_RESERVE_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    private static final long CLEANUP_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long DRIVER_GUARD_NANOS = TimeUnit.MILLISECONDS.toNanos(150);
    private static final Logger LOG = LoggerFactory.getLogger(PracticeTransactions.class);
    private static final String URL = "jdbc:mysql://127.0.0.1:3306/quiz_training_test";
    private final OpenConnection open;
    private final LongSupplier nanoTime;
    private final IntSupplier jitter;
    private final Pause pause;

    @org.springframework.beans.factory.annotation.Autowired
    PracticeTransactions(Environment env) {
        this(source(env), System::nanoTime,
                () -> ThreadLocalRandom.current().nextInt(26), Thread::sleep);
    }

    PracticeTransactions(OpenConnection open, LongSupplier nanoTime, IntSupplier jitter, Pause pause) {
        this.open = open;
        this.nanoTime = nanoTime;
        this.jitter = jitter;
        this.pause = pause;
    }

    private static OpenConnection source(Environment env) {
        String user = env.getProperty("QUIZ_PRACTICE_DB_USER", "");
        String password = env.getProperty("QUIZ_PRACTICE_DB_PASSWORD", "");
        String url = env.getProperty("QUIZ_PRACTICE_DB_URL");
        CourseDatabaseTarget course = CourseDatabaseTarget.configured(env::getProperty);
        CourseDatabaseTarget.requireUrl(course, url);
        Set<String> reserved = Set.of("root", "quiz_migrator", "quiz_g2_writer", "quiz_readonly");
        if ((course == null && !URL.equals(url)) || !user.matches("[a-z][a-z0-9_]{2,31}")
                || reserved.contains(user.toLowerCase(Locale.ROOT)) || password.isBlank()) {
            throw new IllegalStateException("Practice requires a dedicated local test database account");
        }
        var properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        // Startup I/O uses a shorter timeout until an opened connection can take the remaining attempt budget.
        properties.setProperty("connectTimeout", "1000");
        properties.setProperty("socketTimeout", "1000");
        properties.setProperty("connectionTimeZone", "+00:00");
        properties.setProperty("forceConnectionTimeZoneToSession", "true");
        properties.setProperty("autoReconnect", "false");
        properties.setProperty("sessionVariables", "innodb_lock_wait_timeout=1,lock_wait_timeout=1");
        if (course != null) properties.setProperty("sslMode", "REQUIRED");
        return course == null
                ? () -> DriverManager.getConnection(URL, properties)
                : () -> course.verify(DriverManager.getConnection(course.jdbcUrl(), properties));
    }

    <T> T run(long requestDeadline, boolean readOnly, Work<T> work) {
        for (int n = 0; ; n++) {
            if (requestDeadline - nanoTime.getAsLong() < ATTEMPT_NANOS + RESPONSE_RESERVE_NANOS
                    || Thread.currentThread().isInterrupted()) {
                if (n > 0) {
                    throw PracticeFailure.retryable();
                }
                throw readOnly ? PracticeFailure.internal() : PracticeFailure.unknown();
            }
            try {
                return attempt(requestDeadline, readOnly, work);
            } catch (RetryDeadlock deadlock) {
                if (deadlock.getSuppressed().length > 0) {
                    var response = PracticeFailure.retryable();
                    response.initCause(deadlock.getCause());
                    for (var failure : deadlock.getSuppressed()) {
                        response.addSuppressed(failure);
                    }
                    throw response;
                }
                if (readOnly || n == 2) {
                    throw PracticeFailure.retryable();
                }
                int wait = (n == 0 ? 50 : 100) + jitter.getAsInt();
                if (requestDeadline - nanoTime.getAsLong() <
                        ATTEMPT_NANOS + RESPONSE_RESERVE_NANOS + TimeUnit.MILLISECONDS.toNanos(wait)) {
                    throw PracticeFailure.retryable();
                }
                try {
                    pause.sleep(wait);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw PracticeFailure.retryable();
                }
            }
        }
    }

    private <T> T attempt(long requestDeadline, boolean readOnly, Work<T> work) {
        long start = nanoTime.getAsLong();
        Budget budget = new Budget(nanoTime, start + Math.min(ATTEMPT_NANOS, requestDeadline - start));
        Connection connection = null;
        boolean begun = false;
        boolean completionRollbackAttempted = false;
        boolean commitAttempted = false;
        boolean commitReturned = false;
        Throwable outgoing = null;
        try {
            connection = open.get();
            budget.limit(connection);
            connection.setTransactionIsolation(readOnly
                    ? Connection.TRANSACTION_REPEATABLE_READ : Connection.TRANSACTION_READ_COMMITTED);
            budget.limit(connection);
            connection.setReadOnly(readOnly);
            budget.limit(connection);
            connection.setAutoCommit(false);
            begun = true;
            T result = work.run(connection, budget);
            budget.limit(connection);
            if (readOnly) {
                completionRollbackAttempted = true;
                connection.rollback();
            } else {
                commitAttempted = true;
                connection.commit();
                commitReturned = true;
            }
            return result;
        } catch (SQLException failure) {
            if (commitAttempted && !commitReturned) {
                var response = response(PracticeFailure.unknown(), failure, CleanupResult.notAttempted("commit attempted"));
                outgoing = response;
                throw response;
            }
            CleanupResult cleanup = !begun
                    ? CleanupResult.notAttempted("transaction not started")
                    : completionRollbackAttempted
                    ? CleanupResult.unconfirmed(failure)
                    : rollback(connection, requestDeadline, failure);
            if (failure.getErrorCode() == 1213 && cleanup.status() == CleanupStatus.CONFIRMED && !readOnly) {
                var retry = new RetryDeadlock(failure);
                outgoing = retry;
                throw retry;
            }
            LOG.warn("Practice JDBC failure, vendor code={}, state={}, cleanupStatus={}, cleanupReason={}",
                    failure.getErrorCode(), failure.getSQLState(), cleanup.status(), cleanup.reason());
            PracticeFailure response;
            if (!begun && !readOnly) {
                response = response(PracticeFailure.unknown(), failure, cleanup);
            } else {
                response = response(PracticeFailure.internal(), failure, cleanup);
            }
            outgoing = response;
            throw response;
        } catch (RuntimeException | Error failure) {
            if (commitAttempted && !commitReturned) {
                var response = response(PracticeFailure.unknown(), failure, CleanupResult.notAttempted("commit attempted"));
                outgoing = response;
                throw response;
            }
            CleanupResult cleanup = begun
                    ? rollback(connection, requestDeadline, failure)
                    : CleanupResult.notAttempted("transaction not started");
            if (cleanup.status() != CleanupStatus.CONFIRMED
                    && !(failure instanceof PracticeFailure problem && "COMMAND_OUTCOME_UNKNOWN".equals(problem.code))) {
                var response = response(PracticeFailure.internal(), failure, cleanup);
                outgoing = response;
                throw response;
            }
            if (!begun && !readOnly && failure instanceof PracticeFailure problem && "INTERNAL_ERROR".equals(problem.code)) {
                var response = response(PracticeFailure.unknown(), failure, cleanup);
                outgoing = response;
                throw response;
            }
            addCleanupFailure(failure, cleanup);
            outgoing = failure;
            throw failure;
        } finally {
            if (connection != null) {
                try {
                    connection.close();
                } catch (SQLException failure) {
                    if (outgoing != null) {
                        outgoing.addSuppressed(failure);
                    }
                    LOG.warn("Practice JDBC close failed, vendor code={}, state={}",
                            failure.getErrorCode(), failure.getSQLState());
                }
            }
        }
    }

    private CleanupResult rollback(Connection connection, long requestDeadline, Throwable failure) {
        if (Thread.currentThread().isInterrupted()) {
            return CleanupResult.notAttempted("thread interrupted");
        }
        if (communicationFailure(failure)) {
            return CleanupResult.notAttempted("connection communication failure");
        }
        long now = nanoTime.getAsLong();
        long available = requestDeadline - now - RESPONSE_RESERVE_NANOS;
        if (available <= DRIVER_GUARD_NANOS) {
            return CleanupResult.notAttempted("cleanup budget unavailable");
        }
        long cleanupDeadline = now + Math.min(CLEANUP_NANOS, available);
        boolean attempted = false;
        try {
            int timeout = driverTimeoutMillis(nanoTime, cleanupDeadline);
            if (timeout == 0) {
                return CleanupResult.notAttempted("cleanup budget unavailable");
            }
            connection.setNetworkTimeout(Runnable::run, timeout);
            attempted = true;
            connection.rollback();
            return CleanupResult.confirmed();
        } catch (SQLException | PracticeFailure cleanupFailure) {
            LOG.warn("Practice JDBC rollback cleanup failed, attempted={}, type={}, state={}", attempted,
                    cleanupFailure.getClass().getSimpleName(),
                    cleanupFailure instanceof SQLException sql ? sql.getSQLState() : null);
            return attempted ? CleanupResult.unconfirmed(cleanupFailure)
                    : CleanupResult.notAttempted("cleanup timeout setup failed", cleanupFailure);
        }
    }

    private static boolean communicationFailure(Throwable failure) {
        var pending = new ArrayDeque<Throwable>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        pending.add(failure);
        while (!pending.isEmpty()) {
            var error = pending.removeFirst();
            if (!seen.add(error)) {
                continue;
            }
            if (error instanceof SocketTimeoutException) {
                return true;
            }
            if (error instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && state.startsWith("08")) {
                    return true;
                }
                if (sql.getNextException() != null) {
                    pending.add(sql.getNextException());
                }
            }
            if (error.getCause() != null) {
                pending.add(error.getCause());
            }
        }
        return false;
    }

    private static PracticeFailure response(PracticeFailure response, Throwable failure, CleanupResult cleanup) {
        response.initCause(failure);
        addCleanupFailure(response, cleanup);
        return response;
    }

    private static void addCleanupFailure(Throwable failure, CleanupResult cleanup) {
        if (cleanup.failure() != null && cleanup.failure() != failure) {
            failure.addSuppressed(cleanup.failure());
        }
    }

    private static int driverTimeoutMillis(LongSupplier clock, long deadline) {
        long remaining = deadline - clock.getAsLong();
        if (remaining <= DRIVER_GUARD_NANOS || Thread.currentThread().isInterrupted()) {
            return 0;
        }
        long guarded = remaining - DRIVER_GUARD_NANOS;
        return (int) Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(guarded));
    }

    record Budget(LongSupplier clock, long deadline) {
        int remainingMillis() {
            return (int) Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - clock.getAsLong()));
        }

        void limit(Connection connection) throws SQLException {
            int timeout = driverTimeoutMillis(clock, deadline);
            if (timeout <= 0) {
                throw PracticeFailure.internal();
            }
            connection.setNetworkTimeout(Runnable::run, timeout);
        }

        void limit(Statement statement) throws SQLException {
            limit(statement.getConnection());
            int remaining = remainingMillis();
            if (remaining == 0 || Thread.currentThread().isInterrupted()) {
                throw PracticeFailure.internal();
            }
            statement.setQueryTimeout(Math.max(1, (remaining + 999) / 1000));
        }
    }

    private enum CleanupStatus { CONFIRMED, UNCONFIRMED, NOT_ATTEMPTED }

    private record CleanupResult(CleanupStatus status, Throwable failure, String reason) {
        static CleanupResult confirmed() {
            return new CleanupResult(CleanupStatus.CONFIRMED, null, "rollback returned");
        }

        static CleanupResult unconfirmed(Throwable failure) {
            return new CleanupResult(CleanupStatus.UNCONFIRMED, failure, "rollback did not return");
        }

        static CleanupResult notAttempted(String reason) {
            return new CleanupResult(CleanupStatus.NOT_ATTEMPTED, null, reason);
        }

        static CleanupResult notAttempted(String reason, Throwable failure) {
            return new CleanupResult(CleanupStatus.NOT_ATTEMPTED, failure, reason);
        }
    }

    @FunctionalInterface
    interface OpenConnection {
        Connection get() throws SQLException;
    }

    @FunctionalInterface
    interface Pause {
        void sleep(long millis) throws InterruptedException;
    }

    @FunctionalInterface
    interface Work<T> {
        T run(Connection connection, Budget budget) throws SQLException;
    }

    private static final class RetryDeadlock extends RuntimeException {
        private RetryDeadlock(Throwable cause) {
            super(cause);
        }
    }
}
