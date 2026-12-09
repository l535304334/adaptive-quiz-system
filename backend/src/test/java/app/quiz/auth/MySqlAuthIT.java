package app.quiz.auth;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in acceptance checks. Use an explicitly authorized, freshly migrated disposable schema. */
class MySqlAuthIT {
    @Test
    void concurrentRegistrationAndInitializationRespectDatabaseConstraints() throws Exception {
        String url = System.getenv("QUIZ_AUTH_DB_URL");
        if (!"true".equals(System.getenv("QUIZ_G2_WRITES_ALLOWED"))
                || url == null || !url.endsWith("/quiz_training_test")) {
            throw new IllegalStateException("This acceptance test requires explicit G2 write approval and quiz_training_test");
        }
        String user = System.getenv("QUIZ_AUTH_DB_USER");
        if (user == null || user.isBlank() || "root".equalsIgnoreCase(user)
                || "quiz_readonly".equalsIgnoreCase(user)) {
            throw new IllegalStateException("Use a dedicated G2 test account");
        }
        String password = System.getenv("QUIZ_AUTH_DB_PASSWORD");
        var source = MySqlAccounts.dataSource(url, user, password);
        var jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users", Long.class))
                .as("Acceptance test requires an empty users table").isZero();
        Clock clock = Clock.systemUTC();
        var accounts = new MySqlAccounts(true, new org.springframework.mock.env.MockEnvironment()
                .withProperty("QUIZ_AUTH_DB_URL", url).withProperty("QUIZ_AUTH_DB_USER", user)
                .withProperty("QUIZ_AUTH_DB_PASSWORD", password), clock);
        var encoder = new BCryptPasswordEncoder(12);
        String samplePassword = UUID.randomUUID().toString();
        String hash = encoder.encode(samplePassword);

        Supplier<Boolean> registration = () -> {
            try {
                accounts.insert("test_learner", hash, Role.LEARNER);
                return true;
            } catch (DuplicateKeyException conflict) {
                return false;
            }
        };
        assertThat(race(registration)).containsExactlyInAnyOrder(true, false);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE account_code = 'test_learner'", Long.class))
                .isEqualTo(1);
        var account = accounts.findByCode("test_learner").orElseThrow();
        assertThat(account.actor().role()).isEqualTo(Role.LEARNER);
        assertThat(account.actor().enabled()).isTrue();
        assertThat(account.passwordHash().equals(samplePassword)).isFalse();
        assertThat(encoder.matches(samplePassword, account.passwordHash())).isTrue();

        var initializer = new AdminInitializer(source, encoder, clock);
        Supplier<Boolean> initialization = () -> {
            String code = "admin_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            try {
                initializer.initialize(code, samplePassword);
                return true;
            } catch (IllegalStateException rejected) {
                assertThat(rejected).hasMessage("Administrator already exists");
                return false;
            } catch (java.sql.SQLException failure) {
                throw new AssertionError("Initialization SQL failed, code=" + failure.getErrorCode());
            }
        };
        assertThat(race(initialization)).containsExactlyInAnyOrder(true, false);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE role = 'ADMIN'", Long.class)).isEqualTo(1);
    }

    private static List<Boolean> race(Supplier<Boolean> action) throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        java.util.concurrent.Callable<Boolean> contestant = () -> {
            ready.countDown();
            if (!start.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Concurrent test did not start");
            }
            return action.get();
        };
        try {
            var first = executor.submit(contestant);
            var second = executor.submit(contestant);
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            return List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }
}
