package app.quiz.practice;

import com.mysql.cj.NativeSession;
import com.mysql.cj.jdbc.JdbcConnection;
import com.mysql.cj.protocol.FullReadInputStream;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.FilterInputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;

final class G3JdbcTrace {
    private static final StackWalker CALLERS = StackWalker.getInstance();
    private final ThreadLocal<Request> current = new ThreadLocal<>();
    private final AtomicLong nextRequest = new AtomicLong();
    private final Map<String, Hook> hooks = new ConcurrentHashMap<>();
    private final Map<String, ConcurrentLinkedQueue<Event>> events = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Event>> completions = new ConcurrentHashMap<>();
    private final Map<String, UnaryOperator<String>> sqlRewrites = new ConcurrentHashMap<>();

    enum Phase { BEFORE, AFTER, FAILURE }

    @FunctionalInterface
    interface Hook {
        void run(Phase phase, Operation operation) throws SQLException;
    }

    record Operation(String name, String sql, Connection raw, int attempt, long connectionId, Throwable failure) {}

    record FailureDetail(String type, int vendorCode, String sqlState) {}

    record Event(String name, String sql, long requestId, int attempt, long connectionId,
                 long startNanos, long elapsedNanos, long driverElapsedNanos, long requestedMillis,
                 int vendorCode, String sqlState, boolean success, boolean driverCalled, boolean driverReturned,
                 int httpStatus, List<FailureDetail> failures) {
        Event(String name, String sql, long requestId, int attempt, long connectionId,
              long startNanos, long elapsedNanos, long driverElapsedNanos, long requestedMillis,
              int vendorCode, String sqlState, boolean success, boolean driverCalled, boolean driverReturned,
              int httpStatus) {
            this(name, sql, requestId, attempt, connectionId, startNanos, elapsedNanos, driverElapsedNanos,
                    requestedMillis, vendorCode, sqlState, success, driverCalled, driverReturned, httpStatus, List.of());
        }

        Event {
            failures = List.copyOf(failures);
        }
    }

    void on(String key, Hook hook) {
        hooks.put(key, hook);
    }

    void off(String key) {
        hooks.remove(key);
    }

    List<Event> events(String key) {
        var recorded = events.get(key);
        return recorded == null ? List.of() : List.copyOf(recorded);
    }

    CompletableFuture<Event> httpCompletion(String key) {
        return completions.computeIfAbsent(key, ignored -> new CompletableFuture<>());
    }

    void rewriteSql(String key, UnaryOperator<String> rewrite) {
        sqlRewrites.put(key, rewrite);
    }

    Map<String, List<Event>> report() {
        var snapshot = new TreeMap<String, List<Event>>();
        events.forEach((key, entries) -> snapshot.put(key, List.copyOf(entries)));
        return Collections.unmodifiableMap(snapshot);
    }

    Filter filter() {
        return (request, response, chain) -> {
            var key = ((HttpServletRequest) request).getHeader("Idempotency-Key");
            if (key == null) {
                chain.doFilter(request, response);
                return;
            }
            var state = new Request(nextRequest.incrementAndGet(), hooks.get(key),
                    events.computeIfAbsent(key, ignored -> new ConcurrentLinkedQueue<>()),
                    (Long) request.getAttribute(PracticeDeadlineFilter.DEADLINE), sqlRewrites.get(key));
            current.set(state);
            long start = System.nanoTime();
            boolean success = false;
            try {
                state.notify(Phase.BEFORE, null, "http", null, null);
                chain.doFilter(request, response);
                state.notify(Phase.AFTER, null, "http", null, null);
                success = true;
            } catch (SQLException error) {
                state.notifyFailure(null, "http", null, error);
                throw new ServletException(error);
            } catch (IOException | ServletException | RuntimeException | Error error) {
                state.notifyFailure(null, "http", null, error);
                throw error;
            } finally {
                current.remove();
                var event = new Event("http", null, state.id, state.attempts, -1,
                        start, System.nanoTime() - start, 0, 0,
                        0, null, success, false, false, ((HttpServletResponse) response).getStatus());
                state.events.add(event);
                var completion = completions.remove(key);
                if (completion != null) {
                    completion.complete(event);
                }
            }
        };
    }

    long nanoTime() {
        var state = current.get();
        long wall = System.nanoTime();
        if (state == null) {
            return wall;
        }
        long now = wall + state.clockOffsetNanos;
        state.lastClockRead = now;
        if (state.watchAttemptExpiry && now - state.active.startedAt >= PracticeTransactions.ATTEMPT_NANOS
                && calledFrom(PracticeTransactions.Budget.class, "limit")) {
            state.watchAttemptExpiry = false;
            state.events.add(new Event("attempt-budget-expired", null, state.id, state.active.number,
                    state.active.connectionId, wall, now - state.active.startedAt, 0,
                    TimeUnit.NANOSECONDS.toMillis(state.clockOffsetNanos), 0, null, true, false, false, 0));
        }
        if (state.watchAdmission && calledFrom(PracticeTransactions.class, "run")) {
            state.watchAdmission = false;
            state.events.add(new Event("request-admission", null, state.id, 0, -1, wall,
                    state.requestDeadline - now, 0, TimeUnit.NANOSECONDS.toMillis(state.clockOffsetNanos),
                    0, null, true, false, false, 0));
        }
        return now;
    }

    private static boolean calledFrom(Class<?> type, String method) {
        // Filter out unrelated clock reads, including the cleanup call to Budget.remainingMillis().
        return CALLERS.walk(frames -> frames.anyMatch(frame ->
                frame.getClassName().equals(type.getName()) && frame.getMethodName().equals(method)));
    }

    void watchAdmission() {
        var state = current.get();
        if (state == null || state.requestDeadline == null) {
            throw new IllegalStateException("07: request admission requires the production HTTP deadline");
        }
        state.watchAdmission = true;
    }

    long watchAttemptExpiry(Connection raw) {
        var state = current.get();
        if (state == null || state.active == null || state.active.raw != raw) {
            throw new IllegalStateException("07: expiry watch requires the active practice transaction");
        }
        state.watchAttemptExpiry = true;
        return state.active.startedAt + PracticeTransactions.ATTEMPT_NANOS;
    }

    void recordRequestExpiry() {
        var state = current.get();
        long now = System.nanoTime();
        if (state == null || state.requestDeadline == null || state.clockOffsetNanos != 0
                || now - state.requestDeadline < 0) {
            throw new AssertionError("07: real JDBC wait did not reach the request deadline");
        }
        state.events.add(new Event("request-budget-expired", null, state.id, 0, -1, now,
                PracticeTransactions.REQUEST_NANOS + (now - state.requestDeadline), 0, 0,
                0, null, true, false, false, 0));
    }

    void advanceMillis(long millis) {
        var state = current.get();
        if (state == null || millis < 0) {
            throw new IllegalStateException("Clock may advance only inside a traced request");
        }
        state.clockOffsetNanos = Math.addExact(state.clockOffsetNanos, TimeUnit.MILLISECONDS.toNanos(millis));
    }

    PracticeTransactions.OpenConnection wrap(PracticeTransactions.OpenConnection source) {
        return () -> {
            var state = current.get();
            if (state == null) {
                return source.get();
            }
            var use = new Attempt(++state.attempts, state.lastClockRead);
            state.active = use;
            state.watchAttemptExpiry = false;
            try {
                observe(state, use, "open", null, () -> {
                    use.raw = source.get();
                    if (use.raw instanceof JdbcConnection mysql) {
                        use.connectionId = mysql.getId();
                    }
                    return use.raw;
                });
                if (state.rewrite != null) {
                    state.events.add(new Event("attempt-clock-start", null, state.id, use.number, use.connectionId,
                            use.startedAt, 0, 0, 0, 0, null, true, false, false, 0));
                }
                return wrapConnection(state, use);
            } catch (Throwable error) {
                if (use.raw != null) {
                    try {
                        use.raw.close();
                    } catch (SQLException close) {
                        error.addSuppressed(close);
                    }
                }
                if (error instanceof SQLException sql) {
                    throw sql;
                }
                if (error instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (error instanceof Error fatal) {
                    throw fatal;
                }
                throw new AssertionError(error);
            }
        };
    }

    <T> T jdbcStage(String name, Connection raw, String sql, JdbcCall<T> action) throws SQLException {
        var state = current.get();
        if (state == null) {
            return action.run();
        }
        var use = state.active != null && (state.active.raw == null || state.active.raw == raw)
                ? state.active : new Attempt(0, 0);
        var previous = use.raw;
        use.raw = raw;
        if (raw instanceof JdbcConnection mysql) {
            use.connectionId = mysql.getId();
        }
        try {
            return observe(state, use, name, sql, () -> {
                var result = action.run();
                if (result instanceof JdbcConnection mysql) {
                    use.connectionId = mysql.getId();
                }
                return result;
            });
        } catch (SQLException | RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new AssertionError(failure);
        } finally {
            use.raw = previous;
        }
    }

    @FunctionalInterface
    interface JdbcCall<T> {
        T run() throws SQLException;
    }

    PracticeTransactions.Pause pause() {
        return millis -> {
            var state = current.get();
            if (state == null) {
                Thread.sleep(millis);
                return;
            }
            long start = System.nanoTime();
            boolean success = false;
            try {
                Thread.sleep(millis);
                success = true;
            } finally {
                var elapsed = System.nanoTime() - start;
                state.events.add(new Event("sleep", null, state.id, state.attempts, -1,
                        start, elapsed, elapsed, millis, 0, null, success, true, success, 0));
            }
        };
    }

    private Connection wrapConnection(Request state, Attempt attempt) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    String name = method.getName();
                    if (name.equals("prepareStatement")) {
                        if (state.rewrite != null && args[0] instanceof String sql) {
                            args[0] = state.rewrite.apply(sql);
                        }
                        var statement = (PreparedStatement) invoke(attempt.raw, method, args);
                        return wrapStatement(state, attempt, (Connection) proxy, statement, (String) args[0]);
                    }
                    return switch (name) {
                        case "setNetworkTimeout" -> observe(state, attempt, name, null,
                                ((Number) args[1]).longValue(), () -> invoke(attempt.raw, method, args));
                        case "commit", "rollback", "close", "setTransactionIsolation", "setReadOnly", "setAutoCommit" ->
                                observe(state, attempt, name, null, () -> invoke(attempt.raw, method, args));
                        default -> invoke(attempt.raw, method, args);
                    };
                });
    }

    private PreparedStatement wrapStatement(Request state, Attempt attempt, Connection wrapped,
                                            PreparedStatement statement, String sql) {
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getConnection")) {
                        return wrapped;
                    }
                    if (method.getName().equals("setQueryTimeout")) {
                        return observe(state, attempt, method.getName(), sql,
                                TimeUnit.SECONDS.toMillis(((Number) args[0]).longValue()),
                                () -> invoke(statement, method, args));
                    }
                    return method.getName().startsWith("execute")
                            ? observe(state, attempt, method.getName(), sql, () -> invoke(statement, method, args))
                            : invoke(statement, method, args);
                });
    }

    private static Object invoke(Object target, Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private <T> T observe(Request state, Attempt attempt, String name, String sql, DriverCall<T> call) throws Throwable {
        return observe(state, attempt, name, sql, 0, call);
    }

    private <T> T observe(Request state, Attempt attempt, String name, String sql,
                          long requestedMillis, DriverCall<T> call) throws Throwable {
        long start = System.nanoTime();
        long driverElapsed = 0;
        boolean driverCalled = false;
        boolean driverReturned = false;
        Throwable failure = null;
        try {
            state.notify(Phase.BEFORE, attempt, name, sql, null);
            long driverStart = System.nanoTime();
            driverCalled = true;
            T result;
            try {
                result = call.run();
                driverReturned = true;
            } finally {
                driverElapsed = System.nanoTime() - driverStart;
            }
            state.notify(Phase.AFTER, attempt, name, sql, null);
            return result;
        } catch (Throwable error) {
            failure = error;
            state.notifyFailure(attempt, name, sql, error);
            throw error;
        } finally {
            var jdbc = failure instanceof SQLException error ? error : null;
            if (name.equals("duplicate-attempt")) {
                var duplicate = G3FaultEvidence.duplicateError(failure);
                if (duplicate != null) {
                    jdbc = duplicate;
                }
            }
            state.events.add(new Event(name, sql, state.id, attempt.number, attempt.connectionId,
                    start, System.nanoTime() - start, driverElapsed, requestedMillis,
                    jdbc == null ? 0 : jdbc.getErrorCode(), jdbc == null ? null : jdbc.getSQLState(),
                    failure == null, driverCalled, driverReturned, 0, failureDetails(failure)));
        }
    }

    private static List<FailureDetail> failureDetails(Throwable failure) {
        if (failure == null) {
            return List.of();
        }
        var details = new ArrayList<FailureDetail>();
        var pending = new ArrayDeque<Throwable>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        pending.add(failure);
        while (!pending.isEmpty()) {
            var error = pending.removeFirst();
            if (!seen.add(error)) {
                continue;
            }
            var sql = error instanceof SQLException jdbc ? jdbc : null;
            details.add(new FailureDetail(error.getClass().getName(),
                    sql == null ? 0 : sql.getErrorCode(), sql == null ? null : sql.getSQLState()));
            if (sql != null && sql.getNextException() != null) {
                pending.add(sql.getNextException());
            }
            if (error.getCause() != null) {
                pending.add(error.getCause());
            }
        }
        return List.copyOf(details);
    }

    @FunctionalInterface
    private interface DriverCall<T> {
        T run() throws Throwable;
    }

    private static final class Attempt {
        private final int number;
        private final long startedAt;
        private Connection raw;
        private long connectionId = -1;

        private Attempt(int number, long startedAt) {
            this.number = number;
            this.startedAt = startedAt;
        }
    }

    private static final class Request {
        private final long id;
        private final Hook hook;
        private final ConcurrentLinkedQueue<Event> events;
        private final Long requestDeadline;
        private final UnaryOperator<String> rewrite;
        private int attempts;
        private long clockOffsetNanos;
        private long lastClockRead;
        private Attempt active;
        private boolean watchAttemptExpiry;
        private boolean watchAdmission;

        private Request(long id, Hook hook, ConcurrentLinkedQueue<Event> events, Long requestDeadline,
                        UnaryOperator<String> rewrite) {
            this.id = id;
            this.hook = hook;
            this.events = events;
            this.requestDeadline = requestDeadline;
            this.rewrite = rewrite;
        }

        private void notify(Phase phase, Attempt attempt, String name, String sql, Throwable failure) throws SQLException {
            if (hook != null) {
                hook.run(phase, attempt == null
                        ? new Operation(name, sql, null, attempts, -1, failure)
                        : new Operation(name, sql, attempt.raw, attempt.number, attempt.connectionId, failure));
            }
        }

        private void notifyFailure(Attempt attempt, String name, String sql, Throwable error) {
            try {
                notify(Phase.FAILURE, attempt, name, sql, error);
            } catch (Throwable hookError) {
                if (hookError != error) {
                    error.addSuppressed(hookError);
                }
            }
        }
    }

    @FunctionalInterface
    interface CommitObserver {
        void verifyVisible() throws SQLException;
    }

    static final class CommitReplyLoss {
        private volatile boolean observed;
        private volatile boolean dropped;

        boolean observed() {
            return observed;
        }

        boolean dropped() {
            return dropped;
        }
    }

    static CommitReplyLoss dropCommitReply(Connection raw, CommitObserver observer) throws SQLException {
        if (!(raw instanceof JdbcConnection mysql) || !(mysql.getSession() instanceof NativeSession session)) {
            throw new SQLException("Commit reply fixture requires a physical Connector/J connection");
        }
        var channel = session.getProtocol().getSocketConnection();
        try {
            var socket = channel.getMysqlSocket();
            if (socket.getInetAddress() == null || !socket.getInetAddress().isLoopbackAddress()) {
                throw new SQLException("Commit reply fixture requires a loopback socket");
            }
            var receipt = new CommitReplyLoss();
            var input = new FilterInputStream(channel.getMysqlInput()) {
                @Override
                public int read() throws IOException {
                    throw cutoff();
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    if (length == 0) {
                        return 0;
                    }
                    throw cutoff();
                }

                private IOException cutoff() throws IOException {
                    if (!receipt.dropped) {
                        // Connector/J sends COMMIT before attempting the packet read.
                        try {
                            observer.verifyVisible();
                            receipt.observed = true;
                        } catch (SQLException error) {
                            throw new IOException("Commit not independently observed", error);
                        } finally {
                            socket.close();
                        }
                        receipt.dropped = true;
                    }
                    return new IOException("G3 loopback commit reply dropped before consumption");
                }
            };
            channel.setMysqlInput(new FullReadInputStream(input));
            return receipt;
        } catch (IOException error) {
            throw new SQLException("Cannot arm commit reply fixture", error);
        }
    }
}
