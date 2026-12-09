package app.quiz.practice;

import com.mysql.cj.NativeSession;
import com.mysql.cj.jdbc.JdbcConnection;
import com.mysql.cj.protocol.FullReadInputStream;
import com.mysql.cj.protocol.SocketConnection;
import com.mysql.cj.protocol.a.NativeProtocol;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class G3JdbcTraceTest {
    @Test
    void recordsRequestedNetworkAndStatementTimeouts() throws Exception {
        var trace = new G3JdbcTrace();
        var raw = mock(JdbcConnection.class);
        var statement = mock(PreparedStatement.class);
        when(raw.getId()).thenReturn(37L);
        when(raw.prepareStatement("SELECT 1")).thenReturn(statement);
        var request = new MockHttpServletRequest();
        request.addHeader("Idempotency-Key", "key");

        trace.filter().doFilter(request, new MockHttpServletResponse(), (req, res) ->
                assertDoesNotThrow(() -> {
                    try (var connection = trace.wrap(() -> raw).get();
                         var query = connection.prepareStatement("SELECT 1")) {
                        connection.setNetworkTimeout(Runnable::run, 2_850);
                        query.setQueryTimeout(3);
                    }
                }));

        var configured = trace.events("key").stream()
                .filter(event -> event.name().equals("setNetworkTimeout") || event.name().equals("setQueryTimeout"))
                .toList();
        assertEquals(List.of("setNetworkTimeout", "setQueryTimeout"),
                configured.stream().map(G3JdbcTrace.Event::name).toList());
        assertEquals(List.of(2_850L, 3_000L), configured.stream().map(G3JdbcTrace.Event::requestedMillis).toList());
    }

    @Test
    void recordsEveryThrowableInTheJdbcFailureChain() throws Exception {
        var trace = new G3JdbcTrace();
        var raw = mock(JdbcConnection.class);
        var statement = mock(PreparedStatement.class);
        var outer = new SQLException("outer", "08S01", new SocketTimeoutException("socket"));
        outer.setNextException(new SQLException("lock", "HY000", 1205));
        when(raw.getId()).thenReturn(37L);
        when(raw.prepareStatement("UPDATE fixture SET n=1")).thenReturn(statement);
        when(statement.executeUpdate()).thenThrow(outer);
        var request = new MockHttpServletRequest();
        request.addHeader("Idempotency-Key", "key");

        trace.filter().doFilter(request, new MockHttpServletResponse(), (req, res) ->
                assertDoesNotThrow(() -> {
                    try (var connection = trace.wrap(() -> raw).get();
                         var update = connection.prepareStatement("UPDATE fixture SET n=1")) {
                        assertThrows(SQLException.class, update::executeUpdate);
                    }
                }));

        var failed = trace.events("key").stream().filter(event -> event.name().equals("executeUpdate"))
                .findFirst().orElseThrow();
        var component = Arrays.stream(G3JdbcTrace.Event.class.getRecordComponents())
                .filter(candidate -> candidate.getName().equals("failures")).findFirst().orElseThrow();
        String details = component.getAccessor().invoke(failed).toString();
        assertTrue(details.contains("SQLException") && details.contains("08S01")
                && details.contains("1205") && details.contains("SocketTimeoutException"));
    }

    @Test
    void recordsRollbackAndCloseFailuresWithoutClaimingDriverReturn() throws Exception {
        var trace = new G3JdbcTrace();
        var raw = mock(JdbcConnection.class);
        var rollback = new SQLException("rollback unknown", "08007");
        var close = new SQLException("close failed", "08S01");
        when(raw.getId()).thenReturn(37L);
        doAnswer(invocation -> { throw rollback; }).when(raw).rollback();
        doAnswer(invocation -> { throw close; }).when(raw).close();
        var request = new MockHttpServletRequest();
        request.addHeader("Idempotency-Key", "key");

        trace.filter().doFilter(request, new MockHttpServletResponse(), (req, res) ->
                assertDoesNotThrow(() -> {
                    var connection = trace.wrap(() -> raw).get();
                    assertSame(rollback, assertThrows(SQLException.class, connection::rollback));
                    assertSame(close, assertThrows(SQLException.class, connection::close));
                }));

        var cleanup = trace.events("key").stream()
                .filter(event -> event.name().equals("rollback") || event.name().equals("close")).toList();
        assertEquals(List.of("08007", "08S01"), cleanup.stream().map(G3JdbcTrace.Event::sqlState).toList());
        assertTrue(cleanup.stream().allMatch(event -> event.driverCalled() && !event.driverReturned()
                && !event.success() && !event.failures().isEmpty()));
    }

    @Test
    void recordsDriverErrorAndRollbackOnTheSameAttempt() throws Exception {
        var trace = new G3JdbcTrace();
        var raw = mock(JdbcConnection.class);
        var statement = mock(PreparedStatement.class);
        var locked = new SQLException("fixture lock", "HY000", 1205);
        var received = new AtomicReference<G3JdbcTrace.Operation>();
        String sql = "UPDATE fixture SET n=?";
        when(raw.getId()).thenReturn(37L);
        when(raw.prepareStatement(sql)).thenReturn(statement);
        when(statement.executeUpdate()).thenThrow(locked);
        trace.on("key", (phase, op) -> {
            if (op.name().equals("executeUpdate") && phase == G3JdbcTrace.Phase.FAILURE) {
                received.set(op);
            }
        });
        var request = new MockHttpServletRequest();
        request.addHeader("Idempotency-Key", "key");
        trace.filter().doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            assertDoesNotThrow(() -> {
                try (var connection = trace.wrap(() -> raw).get();
                     var wrapped = connection.prepareStatement(sql)) {
                    assertSame(connection, wrapped.getConnection());
                    assertSame(locked, assertThrows(SQLException.class, wrapped::executeUpdate));
                    connection.rollback();
                }
            });
        });
        var events = trace.events("key");
        assertEquals(List.of("open", "executeUpdate", "rollback", "close", "http"),
                events.stream().map(G3JdbcTrace.Event::name).toList());
        assertEquals(1205, events.get(1).vendorCode());
        assertEquals(sql, events.get(1).sql());
        assertEquals(1, events.get(2).attempt());
        assertEquals(37, events.get(3).connectionId());
        assertTrue(events.get(1).driverCalled());
        assertFalse(events.get(1).driverReturned());
        assertTrue(events.get(2).driverReturned());
        assertSame(locked, received.get().failure());
        assertSame(raw, received.get().raw());
        verify(raw).rollback();
    }

    @Test
    void reportsAfterCommitHookFailureAsDistinctFromDriverFailureAndClearsClock() throws Exception {
        var trace = new G3JdbcTrace();
        var raw = mock(Connection.class);
        var observed = new AtomicInteger();
        var shifted = new AtomicLong();
        trace.on("key", (phase, op) -> {
            if (op.name().equals("commit") && phase == G3JdbcTrace.Phase.AFTER) {
                observed.incrementAndGet();
                trace.advanceMillis(3_000);
                shifted.set(trace.nanoTime() - System.nanoTime());
                throw new SQLException("simulated loss after JDBC returned", "08S01");
            }
        });
        var request = new MockHttpServletRequest();
        request.addHeader("Idempotency-Key", "key");
        trace.filter().doFilter(request, new MockHttpServletResponse(), (req, res) ->
                assertDoesNotThrow(() -> {
                    try (var connection = trace.wrap(() -> raw).get()) {
                        assertThrows(SQLException.class, connection::commit);
                    }
                }));
        assertEquals(1, observed.get());
        assertTrue(shifted.get() > 2_000_000_000L);
        assertTrue(Math.abs(trace.nanoTime() - System.nanoTime()) < 1_000_000_000L);
        assertTrue(trace.events("key").stream().filter(e -> e.name().equals("commit"))
                .findFirst().orElseThrow().driverReturned());
        verify(raw).commit();
    }

    @Test
    void recordsExpiryAtTheProductionLimitAndNeverAtTheCleanupClockRead() throws Exception {
        var trace = new G3JdbcTrace();
        var raw = mock(JdbcConnection.class);
        when(raw.getId()).thenReturn(37L);
        var transactions = new PracticeTransactions(trace.wrap(() -> raw), trace::nanoTime, () -> 0, ignored -> {});
        for (String key : List.of("budget-limit", "earlier-failure")) {
            var request = new MockHttpServletRequest();
            request.addHeader("Idempotency-Key", key);
            trace.filter().doFilter(request, new MockHttpServletResponse(), (req, res) ->
                    assertThrows(PracticeFailure.class, () -> transactions.run(
                            System.nanoTime() + PracticeTransactions.REQUEST_NANOS, false, (connection, budget) -> {
                                trace.watchAttemptExpiry(raw);
                                trace.advanceMillis(3000);
                                if (key.equals("earlier-failure")) {
                                    throw new SQLException("unrelated failure before the budget check");
                                }
                                return null;
                            })));
        }
        var expired = trace.events("budget-limit").stream()
                .filter(event -> event.name().equals("attempt-budget-expired")).toList();
        assertEquals(1, expired.size());
        assertEquals(37, expired.get(0).connectionId());
        assertEquals(3000, expired.get(0).requestedMillis());
        assertTrue(expired.get(0).elapsedNanos() >= PracticeTransactions.ATTEMPT_NANOS);
        assertTrue(trace.events("earlier-failure").stream().noneMatch(event ->
                event.name().equals("attempt-budget-expired")));
        verify(raw, never()).commit();
    }

    @Test
    void recordsThePositiveButInsufficientBudgetAtTheRealAdmissionCheck() throws Exception {
        var trace = new G3JdbcTrace();
        long deadline = System.nanoTime() + PracticeTransactions.REQUEST_NANOS;
        var request = new MockHttpServletRequest();
        request.addHeader("Idempotency-Key", "margin");
        request.setAttribute(PracticeDeadlineFilter.DEADLINE, deadline);
        trace.on("margin", (phase, op) -> {
            if (phase == G3JdbcTrace.Phase.BEFORE && op.name().equals("http")) {
                trace.advanceMillis(17000);
                trace.watchAdmission();
            }
        });
        var completed = trace.httpCompletion("margin");
        var transactions = new PracticeTransactions(trace.wrap(() -> {
            throw new AssertionError("the production admission check must not open a connection");
        }), trace::nanoTime, () -> 0, ignored -> {});
        trace.filter().doFilter(request, new MockHttpServletResponse(), (req, res) ->
                assertEquals("COMMAND_OUTCOME_UNKNOWN", assertThrows(PracticeFailure.class,
                        () -> transactions.run(deadline, false, (connection, budget) -> null)).code));
        var margin = trace.events("margin").get(0);
        assertEquals("request-admission", margin.name());
        assertTrue(margin.elapsedNanos() > 0 && margin.elapsedNanos() <= TimeUnit.SECONDS.toNanos(3));
        assertEquals("http", completed.join().name());
        assertTrue(trace.events("margin").stream().noneMatch(event -> event.name().equals("open")));
    }

    @Test
    void exposesHttpHookFailureAndKeepsTimingSnapshotsImmutable() {
        var trace = new G3JdbcTrace();
        var injected = new SQLException("injected before the filter chain");
        var phases = new java.util.ArrayList<G3JdbcTrace.Phase>();
        trace.on("key", (phase, op) -> {
            assertEquals("http", op.name());
            phases.add(phase);
            if (phase == G3JdbcTrace.Phase.BEFORE) {
                throw injected;
            }
        });
        var request = new MockHttpServletRequest();
        request.addHeader("Idempotency-Key", "key");
        var filter = trace.filter();
        var failure = assertThrows(ServletException.class, () -> filter.doFilter(request, new MockHttpServletResponse(),
                (req, res) -> { throw new AssertionError("must not enter the chain"); }));
        assertSame(injected, failure.getCause());
        assertEquals(List.of(G3JdbcTrace.Phase.BEFORE, G3JdbcTrace.Phase.FAILURE), phases);
        var snapshot = trace.report();
        assertFalse(snapshot.get("key").get(0).success());
        assertThrows(UnsupportedOperationException.class, snapshot::clear);
        assertThrows(UnsupportedOperationException.class, snapshot.get("key")::clear);
    }

    @Test
    void withholdsLoopbackReplyUntilIndependentVisibilityIsChecked() throws Exception {
        var raw = mock(JdbcConnection.class);
        var session = mock(NativeSession.class);
        var protocol = mock(NativeProtocol.class);
        var channel = mock(SocketConnection.class);
        var socket = mock(Socket.class);
        var bytes = new ByteArrayInputStream(new byte[]{2, 3, 5, 7});
        var installed = new AtomicReference<FullReadInputStream>();
        var observed = new AtomicInteger();
        when(raw.getSession()).thenReturn(session);
        when(session.getProtocol()).thenReturn(protocol);
        when(protocol.getSocketConnection()).thenReturn(channel);
        when(channel.getMysqlSocket()).thenReturn(socket);
        when(socket.getInetAddress()).thenReturn(InetAddress.getLoopbackAddress());
        when(channel.getMysqlInput()).thenReturn(new FullReadInputStream(bytes));
        doAnswer(invocation -> {
            installed.set(invocation.getArgument(0));
            return null;
        }).when(channel).setMysqlInput(any());

        var receipt = G3JdbcTrace.dropCommitReply(raw, () -> {
            assertEquals(4, bytes.available());
            assertDoesNotThrow(() -> verify(socket, never()).close());
            observed.incrementAndGet();
        });
        assertEquals(0, observed.get());
        assertFalse(receipt.dropped());
        assertThrows(IOException.class, () -> installed.get().readFully(new byte[4]));
        assertTrue(receipt.observed());
        assertTrue(receipt.dropped());
        assertEquals(1, observed.get());
        assertEquals(4, bytes.available());
        verify(socket).close();
    }
}
