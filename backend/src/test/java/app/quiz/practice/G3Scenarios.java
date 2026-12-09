package app.quiz.practice;

import com.mysql.cj.jdbc.JdbcConnection;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;

/** Test-only scenarios for the separately approved second G3 phase. */
final class G3Scenarios implements AutoCloseable {
    private static final String SESSIONS = "/practice/sessions";
    static final String WRONG = "{\"selectedKeys\":[\"B\"]}";
    private static final String CORRECT = "{\"selectedKeys\":[\"A\"]}";
    private static final String EMPTY = "{}";
    private static final String SERVER_WAIT = "SELECT SLEEP(?)";
    private static final String KEY_VALUES = "VALUES (?,?,?,?,'1',?,?,?,?)";
    private static final String TIMED_KEY_SELECT = "SELECT ?,?,?,?,'1',?,?,?,? FROM DUAL WHERE SLEEP(5) = 0";
    private final ExecutorService calls = Executors.newCachedThreadPool();
    private final G3Database db;
    private final G3JdbcTrace trace;
    private final G3Web web;
    private final G3Web.Client a;
    private final G3Web.Client b;

    G3Scenarios(G3Database db, G3JdbcTrace trace, G3Web web, G3Web.Client a, G3Web.Client b) {
        this.db = db;
        this.trace = trace;
        this.web = web;
        this.a = a;
        this.b = b;
    }

    void run() throws Exception {
        long a1 = sameUser();
        long b1 = differentUsers(a1);
        long item = concurrentIssue(b1);
        conflictAndReplay(b1, item);
        deadlocks(false);
        deadlocks(true);
        long a4 = start(a, "06-start", special("DS02", "MEDIUM"));
        long pending = issue(a, a4, "06-issue");
        lockTimeout(a4, pending);
        deadline(a4, pending);
        duplicateAttempt(a4, pending);
        lostHttpResponse(a4, pending);
        lostCommitReply();
        recoveryAndStates();
        recommendationModes();
        verifyLedger();
    }

    private long sameUser() throws Exception {
        String first = key("01-first");
        String second = key("01-second");
        var locked = new CountDownLatch(1);
        var checked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        holdAfterUserLock(first, locked, release);
        trace.on(second, (phase, op) -> {
            if (phase == G3JdbcTrace.Phase.BEFORE && userLock(op)) {
                requireBusyUser(op.raw(), a.userId());
                checked.countDown();
            }
        });
        var left = submit(() -> a.post(SESSIONS, first, special("DS01", "EASY")));
        try {
            await(locked);
            var right = submit(() -> a.post(SESSIONS, second, special("DS01", "EASY")));
            try {
                await(checked);
                assertThat(right.isDone()).isFalse();
            } finally {
                release.countDown();
            }
            long sid = id(result(left).requireStatus(201), "sessionId");
            result(right).requireError(409, "ACTIVE_SESSION_EXISTS");
            return sid;
        } finally {
            release.countDown();
        }
    }

    private long differentUsers(long sid) throws Exception {
        var beforeCommit = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        String endKey = key("02-end");
        trace.on(endKey, (phase, op) -> {
            if (phase == G3JdbcTrace.Phase.BEFORE && op.name().equals("commit")) {
                beforeCommit.countDown();
                await(release);
            }
        });
        var finish = submit(() -> a.post(session(sid) + "/end", endKey, EMPTY));
        try {
            await(beforeCommit);
            long b1 = start(b, "02-start", special("DS01", "EASY"));
            assertThat(row(db.snapshot(), "practice_sessions", b1).get("status")).isEqualTo("ACTIVE");
            return b1;
        } finally {
            release.countDown();
            assertThat(result(finish).requireStatus(200).path("status").asText()).isEqualTo("FINISHED");
        }
    }

    private long concurrentIssue(long sid) throws Exception {
        String key = key("03-issue");
        String path = session(sid) + "/items";
        var firstLocked = new CountDownLatch(1);
        var secondChecked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var starts = new AtomicInteger();
        trace.on(key, (phase, op) -> {
            if (!userLock(op)) {
                return;
            }
            if (phase == G3JdbcTrace.Phase.BEFORE && starts.incrementAndGet() == 2) {
                requireBusyUser(op.raw(), b.userId());
                secondChecked.countDown();
            }
            if (phase == G3JdbcTrace.Phase.AFTER && firstLocked.getCount() != 0) {
                firstLocked.countDown();
                await(release);
            }
        });
        var first = submit(() -> b.post(path, key, EMPTY));
        try {
            await(firstLocked);
            var second = submit(() -> b.post(path, key, EMPTY));
            try {
                await(secondChecked);
            } finally {
                release.countDown();
            }
            var r1 = result(first);
            var r2 = result(second);
            assertThat(r2.requireStatus(200)).isEqualTo(r1.requireStatus(200));
            assertThat(r1.requestId()).isNotBlank().isNotEqualTo(r2.requestId());
            a.get(session(sid)).requireError(404, "RESOURCE_NOT_FOUND");
            return id(r1.data().path("item"), "itemId");
        } finally {
            release.countDown();
        }
    }

    private void conflictAndReplay(long sid, long item) throws Exception {
        var first = b.post(answer(sid, item), key("04-answer"), WRONG).requireStatus(200);
        assertThat(first.path("isCorrect").asBoolean(true)).isFalse();
        assertThat(first.path("progress").path("status").asText()).isEqualTo("COMPLETED");
        var committed = db.snapshot();
        b.post(answer(sid, item), key("04-answer"), CORRECT).requireError(409, "IDEMPOTENCY_CONFLICT");
        assertThat(b.post(answer(sid, item), key("04-answer"), WRONG).requireStatus(200)).isEqualTo(first);
        unchanged(committed);
    }

    private void deadlocks(boolean exhaust) throws Exception {
        String label = exhaust ? "05b" : "05a";
        String key = key(label + "-end");
        long sid = start(a, label + "-start", special("DS01", "EASY"));
        var before = db.snapshot();
        var blocker = new AtomicReference<DeadlockBlocker>();
        trace.on(key, (phase, op) -> {
            if (!query(op, "practice_sessions") || !op.sql().endsWith(" FOR UPDATE")
                    || (!exhaust && op.attempt() > 1)) {
                return;
            }
            if (phase == G3JdbcTrace.Phase.BEFORE) {
                blocker.set(beginDeadlock(sid, label, op.attempt()));
            } else if (phase == G3JdbcTrace.Phase.FAILURE) {
                finishDeadlock(blocker);
            }
        });
        try {
            var response = a.post(session(sid) + "/end", key, EMPTY);
            if (exhaust) {
                response.requireError(503, "COMMAND_RETRYABLE");
                unchanged(before);
                a.post(session(sid) + "/end", key(label + "-close"), EMPTY).requireStatus(200);
            } else {
                assertThat(response.requireStatus(200).path("status").asText()).isEqualTo("FINISHED");
            }
            assertVendor(key, 1213, exhaust ? 3 : 1);
            assertOperations(key, "open", exhaust ? 3 : 2);
            assertOperations(key, "rollback", exhaust ? 3 : 1);
            assertOperations(key, "sleep", exhaust ? 2 : 1);
            var events = trace.events(key);
            var opens = events.stream().filter(event -> event.name().equals("open")).toList();
            assertThat(opens).allMatch(event -> event.success() && event.connectionId() > 0);
            assertThat(opens.stream().map(G3JdbcTrace.Event::connectionId).distinct()).hasSize(opens.size());
            for (int i = 1; i < opens.size(); i++) {
                var next = opens.get(i);
                assertThat(events).anyMatch(event -> event.name().equals("rollback") && event.success()
                        && event.attempt() == next.attempt() - 1
                        && event.startNanos() + event.elapsedNanos() <= next.startNanos());
            }
            assertThat(events.stream().filter(event -> event.name().equals("sleep"))
                    .map(G3JdbcTrace.Event::requestedMillis).toList())
                    .isEqualTo(exhaust ? List.of(75L, 125L) : List.of(75L));
            assertThat(db.snapshot().rows("command_idempotency"))
                    .noneMatch(row -> row.get("idempotency_key").startsWith(key(label + "-pad")));
        } finally {
            finishDeadlock(blocker);
        }
    }

    private DeadlockBlocker beginDeadlock(long sid, String label, int attempt) throws SQLException {
        Connection raw = db.practice();
        try {
            raw.setAutoCommit(false);
            one(raw, "SELECT id FROM practice_sessions WHERE id=? FOR UPDATE", sid);
            for (int i = 1; i <= 8; i++) {
                try (var pad = raw.prepareStatement("""
                        INSERT INTO command_idempotency (user_id,command_type,idempotency_key,request_fingerprint,
                            fingerprint_version,http_status,response_body_json,resource_id,completed_at)
                        VALUES (?,'END',?,?,'1',200,'{}',?,UTC_TIMESTAMP(6))
                        """)) {
                    pad.setLong(1, b.userId());
                    pad.setString(2, key(label + "-pad-" + attempt + "-" + i));
                    pad.setBytes(3, new byte[32]);
                    pad.setLong(4, sid);
                    assertThat(pad.executeUpdate()).isEqualTo(1);
                }
            }
            var reverse = submit(() -> {
                try {
                    one(raw, "SELECT role,status FROM users WHERE id=? FOR UPDATE", a.userId());
                    return 0;
                } catch (SQLException e) {
                    return e.getErrorCode();
                } finally {
                    rollback(raw);
                }
            });
            return new DeadlockBlocker(raw, reverse);
        } catch (SQLException | RuntimeException | Error failure) {
            rollback(raw);
            throw failure;
        }
    }

    private static void finishDeadlock(AtomicReference<DeadlockBlocker> ref) throws SQLException {
        var blocker = ref.getAndSet(null);
        if (blocker != null) {
            try {
                assertThat(result(blocker.reverse())).as("auxiliary connection was not chosen as deadlock victim")
                        .isEqualTo(0);
            } finally {
                if (!blocker.raw().isClosed()) {
                    blocker.raw().close();
                }
            }
        }
    }

    private void lockTimeout(long sid, long item) throws Exception {
        String key = key("06-submit");
        var before = db.snapshot();
        try (var blocker = db.practice()) {
            blocker.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            blocker.setAutoCommit(false);
            try (var select = blocker.prepareStatement("""
                    SELECT resource_id FROM command_idempotency FORCE INDEX (uq_command_scope)
                    WHERE user_id=? AND command_type='SUBMIT' AND idempotency_key=? FOR SHARE
                    """)) {
                select.setLong(1, a.userId());
                select.setString(2, key);
                try (var rows = select.executeQuery()) {
                    assertThat(rows.next()).isFalse();
                }
                a.post(answer(sid, item), key, WRONG).requireError(500, "INTERNAL_ERROR");
                assertVendor(key, 1205, 1);
                assertOperations(key, "open", 1);
                assertRollback(key);
                assertOperations(key, "commit", 0);
                var events = trace.events(key);
                assertThat(events).anyMatch(event -> event.vendorCode() == 1205 && event.driverCalled()
                        && event.name().equals("executeUpdate") && event.sql().startsWith("INSERT INTO command_idempotency"));
                for (String write : List.of("INSERT INTO answer_attempts", "INSERT INTO linucb_model_states",
                        "UPDATE session_items", "UPDATE practice_sessions")) {
                    assertThat(events).anyMatch(event -> event.success() && event.name().equals("executeUpdate")
                            && event.sql().startsWith(write));
                }
            } finally {
                blocker.rollback();
            }
        }
        unchanged(before);
    }

    private void deadline(long sid, long item) throws Exception {
        var before = db.snapshot();
        attemptDeadline(sid, item, before, false);
        attemptDeadline(sid, item, before, true);
        connectionAcquisitionDeadline(sid, item, before);
        inFlightStatementDeadline(sid, item, before);
        String command = key("07-command");
        trace.on(command, (phase, op) -> {
            if (phase == G3JdbcTrace.Phase.BEFORE && op.name().equals("http")) {
                trace.advanceMillis(17000);
                trace.watchAdmission();
            }
        });
        a.post(answer(sid, item), command, WRONG).requireError(503, "COMMAND_OUTCOME_UNKNOWN");
        assertOperations(command, "request-admission", 1);
        assertThat(trace.events(command).stream().filter(event -> event.name().equals("request-admission"))
                .findFirst().orElseThrow().elapsedNanos())
                .as("07: positive request time remains, but it cannot fit a full attempt and response reserve")
                .isBetween(1L, PracticeTransactions.ATTEMPT_NANOS + PracticeTransactions.RESPONSE_RESERVE_NANOS - 1);
        assertOperations(command, "open", 0);
        unchanged(before);
        wallClockDeadline(sid, item, before);
    }

    private void attemptDeadline(long sid, long item, G3Database.Snapshot before, boolean wallClock) throws Exception {
        String key = key(wallClock ? "07-attempt-io" : "07-attempt");
        trace.on(key, (phase, op) -> {
            if (phase == G3JdbcTrace.Phase.AFTER && insertsKey(op)) {
                if (wallClock) {
                    waitThroughAttemptBudget(op.raw());
                } else {
                    trace.watchAttemptExpiry(op.raw());
                    trace.advanceMillis(3000);
                }
            }
        });
        var response = a.post(answer(sid, item), key, WRONG);
        response.requireError(500, "INTERNAL_ERROR");
        G3FaultEvidence.requireAttemptExpiry(trace.events(key), wallClock);
        unchanged(before);
        System.out.printf("G3 key=%s budget=%s verdict=confirmed_rollback snapshot=unchanged client_full_ns=%d%n",
                key, wallClock ? "real_io" : "logical", response.elapsed().toNanos());
    }

    private void connectionAcquisitionDeadline(long sid, long item, G3Database.Snapshot before) throws Exception {
        String key = key("07-open-io");
        trace.on(key, (phase, op) -> {
            if (phase == G3JdbcTrace.Phase.AFTER && op.name().equals("jdbc-session-check")) {
                waitThroughAttemptBudget(op.raw());
            }
        });
        var response = a.post(answer(sid, item), key, WRONG);
        response.requireError(503, "COMMAND_OUTCOME_UNKNOWN");
        var events = trace.events(key);
        var connected = oneEvent(events, "jdbc-connect");
        var open = oneEvent(events, "open");
        var expiry = oneEvent(events, "attempt-budget-expired");
        var close = oneEvent(events, "close");
        assertThat(connected.connectionId()).as("07: acquisition uses a real physical connection").isPositive();
        assertThat(List.of(open.connectionId(), expiry.connectionId(), close.connectionId()))
                .containsOnly(connected.connectionId());
        assertThat(connected.success() && open.success() && close.driverReturned() && close.success())
                .as("07: successful physical connection, acquisition, and close").isTrue();
        assertThat(open.startNanos() + open.elapsedNanos() <= expiry.startNanos()
                && close.startNanos() >= expiry.startNanos() && expiry.requestedMillis() == 0)
                .as("07: the real acquisition reaches the production budget check before closing").isTrue();
        assertThat(events).as("07: acquisition completed real SQL waits on the opened connection").anyMatch(event ->
                event.name().equals("server-wait") && event.driverReturned() && event.success()
                        && event.connectionId() == connected.connectionId());
        for (String operation : List.of("setAutoCommit", "executeQuery", "executeUpdate", "commit", "rollback")) {
            assertOperations(key, operation, 0);
        }
        unchanged(before);
        System.out.printf("G3 key=%s verdict=expired_before_begin snapshot=unchanged client_full_ns=%d%n",
                key, response.elapsed().toNanos());
    }

    private void waitThroughAttemptBudget(Connection raw) throws SQLException {
        long deadline = trace.watchAttemptExpiry(raw);
        assertThat(raw.getNetworkTimeout()).as("07: socket timeout accommodates each short server wait")
                .isGreaterThan(350);
        // Separate short replies keep the socket usable for normal cleanup.
        for (int step = 0; step < 16 && System.nanoTime() - deadline < 0; step++) {
            serverWait(raw, 250);
        }
        assertThat(System.nanoTime() - deadline).as("07: SQL waits crossed the 3s wall-clock budget")
                .isGreaterThanOrEqualTo(0);
    }

    private void inFlightStatementDeadline(long sid, long item, G3Database.Snapshot before) throws Exception {
        String key = key("07-statement-io");
        trace.rewriteSql(key, sql -> {
            if (!sql.startsWith("INSERT INTO command_idempotency")) {
                return sql;
            }
            assertThat(sql).as("07: fault may alter only the configured successful-key INSERT").contains(KEY_VALUES);
            return sql.replace(KEY_VALUES, TIMED_KEY_SELECT);
        });
        var failure = new AtomicReference<Throwable>();
        var appliedNetworkTimeout = new AtomicInteger();
        trace.on(key, (phase, op) -> {
            if (phase == G3JdbcTrace.Phase.BEFORE && op.name().equals("http")) {
                trace.watchAdmission();
                waitWithObserver(4, 4000);
            } else if (insertsKey(op) && op.sql().contains(TIMED_KEY_SELECT)) {
                if (phase == G3JdbcTrace.Phase.BEFORE) {
                    appliedNetworkTimeout.set(op.raw().getNetworkTimeout());
                } else if (phase == G3JdbcTrace.Phase.FAILURE) {
                    failure.set(op.failure());
                }
            }
        });
        var response = new AtomicReference<G3Web.Response>();
        var requestFailure = new AtomicReference<Throwable>();
        try {
            response.set(a.post(answer(sid, item), key, WRONG));
        } catch (Throwable failureThrown) {
            requestFailure.set(failureThrown);
        } finally {
            System.out.printf("G3 key=%s before_key_insert_network_timeout_ms=%d%n", key, appliedNetworkTimeout.get());
        }
        var events = trace.events(key);
        var guardEvidence = new AtomicReference<G3FaultEvidence.NetworkTimeoutEvidence>();
        assertAll("07-statement-io evidence",
                () -> {
                    if (requestFailure.get() != null) {
                        throw requestFailure.get();
                    }
                    assertThat(response.get()).as("07: HTTP response is required").isNotNull();
                },
                () -> {
                    assertThat(response.get()).as("07: HTTP error response is required").isNotNull();
                    response.get().requireError(500, "INTERNAL_ERROR");
                },
                () -> {
                    var evidence = G3FaultEvidence.requireInFlightNetworkGuard(events, TIMED_KEY_SELECT);
                    guardEvidence.set(evidence);
                    assertThat((long) appliedNetworkTimeout.get())
                            .as("07: physical connection used the final traced network timeout")
                            .isEqualTo(evidence.requestedMillis());
                },
                () -> G3FaultEvidence.requireInFlightFault(events, failure.get(), TIMED_KEY_SELECT),
                () -> G3FaultEvidence.requireInFlightTiming(events, TIMED_KEY_SELECT),
                () -> G3FaultEvidence.requireInFlightCleanup(events, failure.get(), TIMED_KEY_SELECT),
                () -> {
                    assertThat(response.get()).as("07: client timing response is required").isNotNull();
                    assertThat(response.get().elapsed())
                            .as("07: real JDBC work returned an error within the client's total deadline")
                            .isBetween(Duration.ofSeconds(18), Duration.ofSeconds(20));
                },
                () -> awaitUserUnlock(key, a.userId()),
                () -> unchanged(before));
        var guard = guardEvidence.get();
        System.out.printf("G3 key=%s attempt_start_ns=%d timeout_sample_ns=%d attempt_deadline_ns=%d "
                        + "network_timeout_ms=%d guarded_max_ms=%d sample_tolerance_ms=%d%n",
                key, guard.attemptStartNanos(), guard.timeoutStartNanos(), guard.attemptDeadlineNanos(),
                guard.requestedMillis(), guard.maximumMillis(), guard.toleranceMillis());
        System.out.printf("G3 key=%s verdict=driver_timeout_locks_released snapshot=unchanged client_full_ns=%d%n",
                key, response.get().elapsed().toNanos());
    }

    private void awaitUserUnlock(String key, long user) throws SQLException, InterruptedException {
        long start = System.nanoTime();
        try (var connection = db.practice()) {
            connection.setAutoCommit(false);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            try {
                do {
                    try {
                        one(connection, "SELECT role,status FROM users WHERE id=? FOR UPDATE NOWAIT", user);
                        long acquired = System.nanoTime();
                        System.out.printf("G3 key=%s lock_probe_connection=%d reacquired_ns=%d probe_elapsed_ns=%d%n",
                                key, ((JdbcConnection) connection).getId(), acquired, acquired - start);
                        return;
                    } catch (SQLException error) {
                        if (error.getErrorCode() != 3572) {
                            throw error;
                        }
                    }
                    TimeUnit.MILLISECONDS.sleep(100);
                } while (System.nanoTime() - deadline < 0);
                throw new AssertionError("07: independent connection could not reacquire the user lock");
            } finally {
                connection.rollback();
            }
        }
    }

    private void wallClockDeadline(long sid, long item, G3Database.Snapshot before) throws Exception {
        String key = key("07-wall-clock");
        var completion = trace.httpCompletion(key);
        trace.on(key, (phase, op) -> {
            if (phase == G3JdbcTrace.Phase.BEFORE && op.name().equals("http")) {
                waitWithObserver(5, 4100);
                trace.recordRequestExpiry();
            }
        });
        assertThatThrownBy(() -> a.post(answer(sid, item), key, WRONG))
                .isInstanceOfSatisfying(G3Web.TransportFailure.class, failure -> {
                    assertThat(failure.deadlineExceeded()).isTrue();
                    assertThat(failure.elapsed()).as("07: client reached its 20s total response deadline")
                            .isGreaterThanOrEqualTo(Duration.ofMillis(19_950));
                    System.out.printf("G3 key=%s client_deadline_ns=%d%n", key, failure.elapsed().toNanos());
                });
        var http = completion.get(10, TimeUnit.SECONDS);
        assertThat(http.httpStatus()).as("07: server rejects new work after the real I/O crossed its deadline")
                .isEqualTo(503);
        assertThat(http.success()).as("07: server completed its HTTP handling").isTrue();
        assertOperations(key, "request-budget-expired", 1);
        assertOperations(key, "server-wait", 5);
        assertOperations(key, "open", 0);
        assertOperations(key, "commit", 0);
        unchanged(before);
        System.out.printf("G3 key=%s budget=real_io verdict=no_attempt snapshot=unchanged server_http_ns=%d%n",
                key, http.elapsedNanos());
    }

    private void waitWithObserver(int steps, int millis) throws SQLException {
        try (var connection = db.observer(trace)) {
            for (int step = 0; step < steps; step++) {
                serverWait(connection, millis);
            }
        }
    }

    private static G3JdbcTrace.Event oneEvent(List<G3JdbcTrace.Event> events, String name) {
        var matching = events.stream().filter(event -> event.name().equals(name)).toList();
        assertThat(matching).as("07: expected one %s event", name).hasSize(1);
        return matching.get(0);
    }

    private void serverWait(Connection raw, int millis) throws SQLException {
        assertThat(raw).as("07: server wait requires a physical Connector/J connection")
                .isInstanceOf(JdbcConnection.class);
        try (var select = raw.prepareStatement(SERVER_WAIT)) {
            select.setDouble(1, millis / 1000.0);
            long start = System.nanoTime();
            try (var rows = trace.jdbcStage("server-wait", raw, SERVER_WAIT, select::executeQuery)) {
                assertThat(rows.next()).as("07: MySQL returned the wait result").isTrue();
                assertThat(rows.getInt(1)).as("07: MySQL completed SLEEP without interruption").isZero();
                assertThat(rows.wasNull()).isFalse();
                assertThat(rows.next()).isFalse();
                assertThat(System.nanoTime() - start).as("07: measured JDBC wait for %dms of server work", millis)
                        .isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(millis - 50));
            }
        }
    }

    private void duplicateAttempt(long sid, long item) throws Exception {
        var before = db.snapshot();
        String key = key("08-answer");
        var failure = new AtomicReference<SQLException>();
        trace.on(key, (phase, op) -> {
            if (phase == G3JdbcTrace.Phase.BEFORE && insertsKey(op)) {
                assertThat(op.raw()).as("08: duplicate INSERT requires the physical Connector/J transaction")
                        .isInstanceOf(JdbcConnection.class);
                String sql = G3FaultEvidence.DUPLICATE_ATTEMPT_SQL;
                try (var duplicate = op.raw().prepareStatement(sql)) {
                    duplicate.setLong(1, item);
                    try {
                        trace.jdbcStage("duplicate-attempt", op.raw(), sql, duplicate::executeUpdate);
                    } catch (SQLException rawFailure) {
                        failure.set(rawFailure);
                        throw rawFailure;
                    }
                    throw new AssertionError("08: duplicate Attempt unexpectedly accepted");
                }
            }
        });
        a.post(answer(sid, item), key, WRONG).requireError(500, "INTERNAL_ERROR");
        G3FaultEvidence.requireDuplicateAttempt(trace.events(key), failure.get());
        unchanged(before);
        System.out.printf("G3 key=%s vendor=1062 state=23000 constraint=uq_attempt_item verdict=confirmed_rollback "
                + "snapshot=unchanged%n", key);
    }

    private void lostHttpResponse(long sid, long item) throws Exception {
        String key = key("09a-answer");
        var committed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        trace.on(key, (phase, op) -> {
            if (phase == G3JdbcTrace.Phase.AFTER && op.name().equals("commit") && committed.getCount() != 0) {
                committed.countDown();
                await(release);
            }
        });
        var abandoned = submit(() -> a.post(answer(sid, item), key, WRONG));
        try {
            await(committed);
            assertCommitted(key, item);
            assertThat(abandoned.cancel(true)).as("HTTP client abandons the in-flight response").isTrue();
        } finally {
            release.countDown();
        }
        verifyReplay(a, sid, item, key);
    }

    private void lostCommitReply() throws Exception {
        long sid = start(b, "09b-start", special("DS01", "EASY"));
        long item = issue(b, sid, "09b-issue");
        String key = key("09b-answer");
        var loss = new AtomicReference<G3JdbcTrace.CommitReplyLoss>();
        trace.on(key, (phase, op) -> {
            if (phase == G3JdbcTrace.Phase.BEFORE && op.name().equals("commit") && loss.get() == null) {
                loss.set(G3JdbcTrace.dropCommitReply(op.raw(), () -> awaitCommitVisible(key, item)));
            }
        });
        b.post(answer(sid, item), key, WRONG).requireError(503, "COMMAND_OUTCOME_UNKNOWN");
        assertThat(loss.get()).isNotNull();
        assertThat(loss.get().observed()).isTrue();
        assertThat(loss.get().dropped()).isTrue();
        assertOperations(key, "open", 1);
        assertOperations(key, "commit", 1);
        assertOperations(key, "rollback", 0);
        assertThat(trace.events(key)).anyMatch(event -> event.name().equals("commit")
                && event.driverCalled() && !event.driverReturned() && !event.success()
                && event.sqlState() != null && event.sqlState().startsWith("08"));
        verifyReplay(b, sid, item, key);
    }

    private void recoveryAndStates() throws Exception {
        long b3 = start(b, "10-b3-start", special("DS01", "EASY"));
        long skipped = issue(b, b3, "10-b3-issue");
        var active = b.get(SESSIONS + "/active").requireStatus(200);
        assertThat(id(active, "sessionId")).isEqualTo(b3);
        assertThat(id(active.path("pendingItem"), "itemId")).isEqualTo(skipped);
        b.post(session(b3) + "/items/" + skipped + "/skip", key("10-skip"), EMPTY).requireStatus(200);
        var exhausted = b.post(session(b3) + "/items", key("10-exhaust"), EMPTY).requireStatus(200);
        assertThat(exhausted.path("kind").asText()).isEqualTo("EXHAUSTED");
        var end = b.post(session(b3) + "/end", key("10-b3-end"), EMPTY).requireStatus(200);
        assertThat(end.path("version").asLong()).isEqualTo(3);
        assertThat(end.path("status").asText()).isEqualTo("EXHAUSTED");
        assertThat(b.get(SESSIONS + "/active").requireStatus(200).isNull()).isTrue();
        assertThat(row(db.snapshot(), "session_items", skipped).get("status")).isEqualTo("SKIPPED");

        long b4 = start(b, "10-b4-start", special("DS01", "EASY"));
        long cancelled = issue(b, b4, "10-b4-issue");
        b.post(session(b4) + "/end", key("10-b4-end"), EMPTY).requireStatus(200);
        var finished = db.snapshot();
        b.post(answer(b4, cancelled), key("10-b4-submit"), WRONG).requireError(409, "SESSION_TERMINAL");
        assertThat(row(finished, "session_items", cancelled).get("status")).isEqualTo("CANCELLED");
        web.anonymous().get(session(b4)).requireError(401, "UNAUTHENTICATED");
        b.postWithoutCsrf(session(b4) + "/end", key("10-csrf"), EMPTY).requireError(403, "CSRF_INVALID");
        unchanged(finished);
    }

    private void recommendationModes() throws Exception {
        var before = db.snapshot();
        a.post(SESSIONS, key("11-wrong-rejected"), "{\"mode\":\"WRONG\",\"scope\":{},\"targetCount\":2}")
                .requireError(422, "INSUFFICIENT_CANDIDATES");
        unchanged(before);
        long b5 = start(b, "11-wrong", "{\"mode\":\"WRONG\",\"scope\":{},\"targetCount\":1}");
        long wrongItem = issue(b, b5, "11-wrong-issue");
        assertThat(b.post(answer(b5, wrongItem), key("11-wrong-answer"), CORRECT)
                .requireStatus(200).path("isCorrect").asBoolean()).isTrue();
        long a5 = start(a, "11-smart", "{\"mode\":\"SMART\",\"scope\":{},\"targetCount\":1}");
        long smart = issue(a, a5, "11-smart-issue");
        var item = row(db.snapshot(), "session_items", smart);
        assertThat(item.get("recommendation_snapshot")).contains("\"SMART\"", "\"eligibleArms\"",
                "\"questionOrderEvidence\"");
        a.post(session(a5) + "/end", key("11-smart-end"), EMPTY).requireStatus(200);
    }

    private void verifyReplay(G3Web.Client client, long sid, long item, String key) throws Exception {
        var committed = db.snapshot();
        var result = client.post(answer(sid, item), key, WRONG);
        var replay = result.requireStatus(200);
        assertThat(id(replay, "itemId")).isEqualTo(item);
        var recovered = client.get(session(sid));
        assertThat(recovered.requireStatus(200).path("lastFeedback")).isEqualTo(replay);
        System.out.printf("G3 key=%s replay_client_ns=%d recovery_client_ns=%d%n", key,
                result.elapsed().toNanos(), recovered.elapsed().toNanos());
        unchanged(committed);
    }

    private void assertCommitted(String key, long item) throws Exception {
        var snapshot = db.snapshot();
        assertThat(snapshot.rows("command_idempotency")).filteredOn(row -> key.equals(row.get("idempotency_key")))
                .hasSize(1);
        assertThat(snapshot.rows("answer_attempts")).filteredOn(row -> Long.toString(item).equals(row.get("item_id")))
                .hasSize(1);
        assertThat(row(snapshot, "session_items", item).get("status")).isEqualTo("ANSWERED");
    }

    private void awaitCommitVisible(String key, long item) throws SQLException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        try (var connection = db.observer();
             var select = connection.prepareStatement("""
                     SELECT COUNT(*) FROM command_idempotency c
                     JOIN answer_attempts a ON a.item_id=c.resource_id
                     JOIN session_items i ON i.id=a.item_id
                     WHERE c.user_id=? AND c.command_type='SUBMIT' AND c.idempotency_key=?
                       AND i.id=? AND i.status='ANSWERED'
                     """)) {
            select.setLong(1, b.userId());
            select.setString(2, key);
            select.setLong(3, item);
            do {
                try (var result = select.executeQuery()) {
                    if (result.next() && result.getInt(1) == 1) {
                        return;
                    }
                }
                try {
                    TimeUnit.MILLISECONDS.sleep(10);
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("G3 commit observation interrupted", failure);
                }
            } while (System.nanoTime() < until);
        }
        throw new SQLException("G3 observer did not see exactly one committed answer on the independent connection");
    }

    private void holdAfterUserLock(String key, CountDownLatch locked, CountDownLatch release) {
        trace.on(key, (phase, op) -> {
            if (phase == G3JdbcTrace.Phase.AFTER && userLock(op)) {
                locked.countDown();
                await(release);
            }
        });
    }

    private void assertVendor(String key, int error, long expected) {
        assertThat(trace.events(key).stream().filter(e -> e.driverCalled() && e.vendorCode() == error).count())
                .isEqualTo(expected);
    }

    private void assertOperations(String key, String operation, long expected) {
        assertThat(trace.events(key).stream().filter(e -> e.name().equals(operation)).count()).isEqualTo(expected);
    }

    private void assertRollback(String key) {
        assertOperations(key, "rollback", 1);
        assertThat(trace.events(key)).anyMatch(event -> event.name().equals("rollback") && event.success());
    }

    private void verifyLedger() throws Exception {
        var snapshot = db.snapshot();
        for (String name : List.of("04-answer", "09a-answer", "09b-answer", "11-wrong-answer")) {
            var entry = snapshot.rows("command_idempotency").stream()
                    .filter(row -> key(name).equals(row.get("idempotency_key"))).findFirst().orElseThrow();
            assertCommitted(key(name), Long.parseLong(entry.get("resource_id")));
        }
        assertThat(snapshot.rows("linucb_model_states"))
                .anyMatch(row -> Long.toString(a.userId()).equals(row.get("user_id"))
                        && "1".equals(row.get("version")) && "1".equals(row.get("effective_updates")))
                .anyMatch(row -> Long.toString(b.userId()).equals(row.get("user_id"))
                        && "3".equals(row.get("version")) && "3".equals(row.get("effective_updates")));
        assertThat(snapshot.rows("practice_sessions")).noneMatch(row -> "ACTIVE".equals(row.get("status")));
        assertThat(snapshot.rows("session_items")).noneMatch(row -> "ISSUED".equals(row.get("status")));
    }

    private static boolean userLock(G3JdbcTrace.Operation op) {
        return query(op, "users") && op.sql().endsWith(" FOR UPDATE");
    }

    private static boolean query(G3JdbcTrace.Operation op, String table) {
        return op.name().equals("executeQuery") && op.sql().contains(" FROM " + table + " ");
    }

    private static boolean insertsKey(G3JdbcTrace.Operation op) {
        return op.name().equals("executeUpdate") && op.sql().startsWith("INSERT INTO command_idempotency");
    }

    static void requireBusyUser(Connection connection, long id) {
        assertThatThrownBy(() -> one(connection, "SELECT role,status FROM users WHERE id=? FOR UPDATE NOWAIT", id))
                .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getErrorCode()).isEqualTo(3572));
    }

    private static void one(Connection connection, String sql, long id) throws SQLException {
        try (var select = connection.prepareStatement(sql)) {
            select.setLong(1, id);
            try (var result = select.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(result.next()).isFalse();
            }
        }
    }

    private static void rollback(Connection connection) throws SQLException {
        try (connection) {
            connection.rollback();
        }
    }

    private void unchanged(G3Database.Snapshot before) throws SQLException {
        var after = db.snapshot();
        assertThat(after.counts()).isEqualTo(before.counts());
        assertThat(after.schema()).isEqualTo(before.schema());
        for (var table : before.counts().keySet()) {
            assertThat(after.rows(table)).as("retained rows in %s", table).isEqualTo(before.rows(table));
        }
    }

    private static java.util.Map<String, String> row(G3Database.Snapshot snapshot, String table, long id) {
        return snapshot.rows(table).stream().filter(row -> Long.toString(id).equals(row.get("id")))
                .findFirst().orElseThrow(() -> new AssertionError("Expected scoped " + table + " row"));
    }

    static String special(String chapter, String difficulty) {
        return "{\"mode\":\"SPECIAL\",\"scope\":{\"chapterCode\":\"" + chapter + "\",\"difficulty\":\""
                + difficulty + "\"},\"targetCount\":1}";
    }

    private static long id(com.fasterxml.jackson.databind.JsonNode body, String field) {
        long value = body.path(field).asLong();
        assertThat(value).as(field).isPositive();
        return value;
    }

    private static long start(G3Web.Client client, String name, String body) throws Exception {
        return id(client.post(SESSIONS, key(name), body).requireStatus(201), "sessionId");
    }

    private static long issue(G3Web.Client client, long sid, String name) throws Exception {
        return id(client.post(session(sid) + "/items", key(name), EMPTY).requireStatus(200).path("item"), "itemId");
    }

    private static String key(String name) { return "g3-r01-" + name; }
    private static String session(long id) { return SESSIONS + "/" + id; }
    private static String answer(long sid, long iid) { return session(sid) + "/items/" + iid + "/answers"; }

    private static void await(CountDownLatch latch) throws SQLException {
        try {
            if (!latch.await(2, TimeUnit.SECONDS)) {
                throw new SQLException("timed out at G3 synchronization point");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException("interrupted at G3 synchronization point", e);
        }
    }

    private <T> Future<T> submit(Callable<T> action) { return calls.submit(action); }

    private static <T> T result(Future<T> future) {
        try {
            return future.get(Duration.ofSeconds(21).toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted G3 concurrent call", failure);
        } catch (Exception failure) {
            throw new AssertionError("G3 concurrent call failed", failure);
        }
    }

    @Override
    public void close() {
        calls.shutdownNow();
    }

    private record DeadlockBlocker(Connection raw, Future<Integer> reverse) {}
}
