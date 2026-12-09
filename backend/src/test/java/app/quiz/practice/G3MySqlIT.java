package app.quiz.practice;

import app.quiz.QuizApplication;
import app.quiz.auth.Actor;
import app.quiz.auth.Role;
import app.quiz.recommendation.PracticeRecommendation;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.core.env.MapPropertySource;

import java.io.ByteArrayInputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class G3MySqlIT {
    static final String LEARNER_A = "g3_r01_a";
    static final String LEARNER_B = "g3_r01_b";

    @Test
    @Timeout(180)
    void authorizedPhase() throws Exception {
        var environment = System.getenv();
        var selection = G3RunGate.select(System.getProperty("quiz.g3.phase"), environment);
        assumeTrue(selection.isPresent(), "G3 integration skipped: explicit phase and matching approval tag required");
        var phase = selection.orElseThrow();
        String learnerA = learnerPassword(environment, "QUIZ_G3_LEARNER_A_PASSWORD");
        String learnerB = learnerPassword(environment, "QUIZ_G3_LEARNER_B_PASSWORD");
        var checkpoint = Path.of(System.getProperty("basedir", "."), "target", "g3-r01-phase1.sha256");
        assertThat(Files.isWritable(checkpoint.getParent())).as("Maven target must be writable for evidence").isTrue();
        try (var channel = FileChannel.open(checkpoint.resolveSibling("g3-r01.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.tryLock()) {
            assertThat(lock).as("only one G3 process in the workspace").isNotNull();
            executePhase(phase, environment, learnerA, learnerB, checkpoint);
        }
    }

    private static void executePhase(G3RunGate phase, Map<String, String> environment,
                                     String learnerA, String learnerB, Path checkpoint) throws Exception {
        if (phase == G3RunGate.PHASE1) {
            assertThat(Files.notExists(checkpoint)).as("first-phase checkpoint must not exist").isTrue();
        } else {
            assertThat(Files.isRegularFile(checkpoint)).as("first-phase checkpoint is required").isTrue();
        }
        var db = new G3Database(environment);
        db.preflight();
        var before = db.snapshot();
        G3Database.verifyProtected(before);
        new TreeMap<>(before.protectedAccounts()).forEach((name, row) ->
                System.out.printf("G3 protected account=%s id=%s role=%s status=%s%n",
                        name, row.get("id"), row.get("role"), row.get("status")));
        System.out.println("G3 preflight counts: " + new TreeMap<>(before.counts()));
        if (phase == G3RunGate.PHASE1) {
            G3Database.verifyFresh(before);
        } else {
            assertThat(digest(before)).as("database has not changed since phase 1")
                    .isEqualTo(Files.readString(checkpoint).strip());
        }
        var trace = new G3JdbcTrace();
        var settings = new MapPropertySource("g3-test-process", Map.ofEntries(
                Map.entry("server.address", "127.0.0.1"),
                Map.entry("server.port", "0"),
                Map.entry("QUIZ_SESSION_COOKIE_SECURE", "false"),
                Map.entry("QUIZ_AUTH_DB_ENABLED", "true"),
                Map.entry("QUIZ_AUTH_DB_URL", G3Database.URL),
                Map.entry("QUIZ_AUTH_DB_USER", G3Database.AUTH_USER),
                Map.entry("QUIZ_AUTH_DB_PASSWORD", environment.get("QUIZ_G3_AUTH_PASSWORD")),
                Map.entry("QUIZ_PRACTICE_DB_ENABLED", "true"),
                Map.entry("QUIZ_PRACTICE_DB_URL", G3Database.URL),
                Map.entry("QUIZ_PRACTICE_DB_USER", G3Database.PRACTICE_USER),
                Map.entry("QUIZ_PRACTICE_DB_PASSWORD", environment.get("QUIZ_G3_PRACTICE_PASSWORD"))));
        try (var context = new SpringApplicationBuilder(QuizApplication.class, Configuration.class)
                .initializers(ctx -> {
                    ctx.getEnvironment().getPropertySources().addFirst(settings);
                    ctx.getBeanFactory().registerSingleton("g3Database", db);
                    ctx.getBeanFactory().registerSingleton("g3JdbcTrace", trace);
                }).run()) {
            int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
            var web = new G3Web(port);
            if (phase == G3RunGate.PHASE1) {
                var a = web.learner(LEARNER_A, learnerA);
                var b = web.learner(LEARNER_B, learnerB);
                assertThat(b.userId()).isNotEqualTo(a.userId());
                db.loadQuestions();
                var seeded = db.snapshot();
                assertThat(seeded.protectedAccounts()).isEqualTo(before.protectedAccounts());
                assertThat(seeded.schema()).isEqualTo(before.schema());
                assertThat(seeded.counts()).isEqualTo(counts(5, 2, 6, 0, 0, 0, 0, 0));
                verifyLearner(seeded, a.userId(), LEARNER_A);
                verifyLearner(seeded, b.userId(), LEARNER_B);
                permissionsAndRollback(db, context.getBean(PracticeService.class),
                        context.getBean(ObjectMapper.class), a.userId());
                var after = db.snapshot();
                assertThat(digest(after)).as("real probe left no practice rows and did not change G2").isEqualTo(digest(seeded));
                Files.writeString(checkpoint, digest(after) + System.lineSeparator(), StandardOpenOption.CREATE_NEW);
                System.out.println("G3 phase 1 retained only fixture users " + a.userId() + ", " + b.userId()
                        + " plus DS01/DS02 and six synthetic questions");
            } else {
                var a = web.existing(LEARNER_A, learnerA);
                var b = web.existing(LEARNER_B, learnerB);
                verifyLearner(before, a.userId(), LEARNER_A);
                verifyLearner(before, b.userId(), LEARNER_B);
                try {
                    try (var scenarios = new G3Scenarios(db, trace, web, a, b)) {
                        scenarios.run();
                    }
                } finally {
                    printTimeline(trace);
                }
                var after = db.snapshot();
                assertThat(after.protectedAccounts()).isEqualTo(before.protectedAccounts());
                assertThat(after.schema()).isEqualTo(before.schema());
                for (String table : List.of("users", "knowledge_points", "questions")) {
                    assertThat(after.rows(table)).isEqualTo(before.rows(table));
                }
                assertThat(after.counts()).isEqualTo(counts(5, 2, 6, 10, 7, 4, 2, 29));
                System.out.println("G3 phase 2 retained counts: " + new TreeMap<>(after.counts()));
            }
        }
    }

    private static void permissionsAndRollback(G3Database db, PracticeService service, ObjectMapper mapper, long user)
            throws Exception {
        try (var connection = db.practice()) {
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            connection.setAutoCommit(false);
            var budget = new PracticeTransactions.Budget(System::nanoTime,
                    System.nanoTime() + PracticeTransactions.ATTEMPT_NANOS);
            var store = new PracticeStore(connection, budget, mapper);
            var actor = new Actor(user, LEARNER_A, Role.LEARNER, true);
            long began = System.nanoTime();
            try {
                try (var probe = connection.prepareStatement("SELECT account_code FROM users WHERE id=?")) {
                    probe.setLong(1, user);
                    assertThatThrownBy(probe::executeQuery).isInstanceOfSatisfying(SQLException.class,
                            failure -> assertThat(failure.getErrorCode()).isIn(1142, 1143));
                }
                assertThat(store.account(user, true)).isEqualTo(new PracticeStore.Account("LEARNER", "ENABLED"));
                try (var contender = db.practice()) {
                    contender.setAutoCommit(false);
                    try {
                        G3Scenarios.requireBusyUser(contender, user);
                    } finally {
                        contender.rollback();
                    }
                }
                for (int version = 1; version <= 2; version++) {
                    var session = command(service, store, actor, PracticeCommand.Type.START, 0, 0,
                            "start-" + version, G3Scenarios.special("DS01", "EASY"));
                    assertThat(session.status()).isEqualTo(201);
                    var issued = command(service, store, actor, PracticeCommand.Type.ISSUE,
                            session.resource(), 0, "issue-" + version, "{}");
                    var answer = command(service, store, actor, PracticeCommand.Type.SUBMIT,
                            session.resource(), issued.resource(), "submit-" + version, G3Scenarios.WRONG);
                    assertThat(answer.data()).isInstanceOfSatisfying(PracticeViews.Feedback.class,
                            feedback -> assertThat(feedback.progress().status()).isEqualTo("COMPLETED"));
                    assertThat(store.model(user, store.item(session.resource(), issued.resource(), false).chapter(), true)
                            .version()).isEqualTo(version);
                }
            } finally {
                long rollback = System.nanoTime();
                connection.rollback();
                System.out.printf("G3 phase 1 probe work_ns=%d rollback_ns=%d%n",
                        rollback - began, System.nanoTime() - rollback);
            }
        }
        try (var another = db.practice()) {
            another.setAutoCommit(false);
            try (var select = another.prepareStatement("SELECT role,status FROM users WHERE id=? FOR UPDATE")) {
                select.setLong(1, user);
                try (var rows = select.executeQuery()) {
                    assertThat(rows.next()).as("independent connection can reacquire fixture lock").isTrue();
                }
            } finally {
                another.rollback();
            }
        }
    }

    private static PracticeService.Result command(PracticeService service, PracticeStore store, Actor actor,
                                                   PracticeCommand.Type type, long sid, long iid, String name, String json)
            throws Exception {
        return service.execute(store, actor, PracticeCommand.parse(type, sid, iid, "g3-r01-probe-" + name,
                new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8))));
    }

    private static String learnerPassword(Map<String, String> env, String variable) {
        String value = env.get(variable);
        if (value == null || !value.matches("[!-~]{24,64}")) {
            throw new IllegalStateException(variable + " requires 24 to 64 printable ASCII characters");
        }
        return value;
    }

    private static void verifyLearner(G3Database.Snapshot snapshot, long actor, String name) {
        assertThat(snapshot.rows("users")).anyMatch(row -> Long.toString(actor).equals(row.get("id"))
                && name.equals(row.get("account_code")) && "LEARNER".equals(row.get("role"))
                && "ENABLED".equals(row.get("status")));
        assertThat(snapshot.protectedAccounts().values()).noneMatch(row -> Long.toString(actor).equals(row.get("id")));
    }

    static Map<String, Integer> counts(int users, int chapters, int questions, int sessions,
                                       int items, int attempts, int models, int keys) {
        return Map.of("users", users, "knowledge_points", chapters, "questions", questions,
                "practice_sessions", sessions, "session_items", items, "answer_attempts", attempts,
                "linucb_model_states", models, "command_idempotency", keys);
    }

    private static String digest(G3Database.Snapshot snapshot) throws Exception {
        var canonical = new TreeMap<String, Object>();
        canonical.put("schema", new TreeMap<>(snapshot.schema()));
        for (String table : snapshot.counts().keySet()) {
            canonical.put(table, snapshot.rows(table).stream().map(row -> new TreeMap<>(row).toString()).sorted().toList());
        }
        byte[] bytes = canonical.toString().getBytes(StandardCharsets.UTF_8);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void printTimeline(G3JdbcTrace trace) {
        new TreeMap<>(trace.report()).forEach((key, events) -> events.forEach(event ->
                System.out.printf("G3 key=%s request=%d try=%d connection=%d op=%s start_ns=%d "
                                + "elapsed_ns=%d driver_ns=%d backoff_ms=%d vendor=%d state=%s "
                                + "success=%s driver_called=%s driver_returned=%s http=%d stage_detail=%s%n",
                        key, event.requestId(), event.attempt(), event.connectionId(), event.name(), event.startNanos(),
                        event.elapsedNanos(), event.driverElapsedNanos(),
                        event.name().equals("sleep") ? event.requestedMillis() : 0, event.vendorCode(),
                        event.sqlState(), event.success(), event.driverCalled(), event.driverReturned(), event.httpStatus(),
                        switch (event.name()) {
                            case "duplicate-attempt" -> "answer_attempts_duplicate_probe";
                            case "server-wait" -> "SELECT SLEEP";
                            case "attempt-budget-expired", "request-budget-expired" ->
                                    "elapsed_ns=budget_time,clock_offset_ms=" + event.requestedMillis();
                            case "request-admission" ->
                                    "elapsed_ns=remaining_request_budget,clock_offset_ms=" + event.requestedMillis();
                            default -> "-";
                        })));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Configuration {
        @Bean
        @Primary
        PracticeRecommendation g3Provider() {
            return new G3Recommendation();
        }

        @Bean
        @Primary
        PracticeTransactions g3Transactions(G3Database db, G3JdbcTrace trace) {
            return new PracticeTransactions(trace.wrap(() -> db.practice(trace)), trace::nanoTime, () -> 25, trace.pause());
        }

        @Bean
        FilterRegistrationBean<jakarta.servlet.Filter> g3TraceFilter(G3JdbcTrace trace) {
            var registration = new FilterRegistrationBean<>(trace.filter());
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
            return registration;
        }
    }
}
