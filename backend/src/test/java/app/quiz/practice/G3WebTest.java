package app.quiz.practice;

import app.quiz.auth.Actor;
import app.quiz.auth.Role;
import app.quiz.auth.UserAccount;
import app.quiz.auth.UserAccounts;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "QUIZ_AUTH_DB_ENABLED=false", "QUIZ_PRACTICE_DB_ENABLED=false", "QUIZ_SESSION_COOKIE_SECURE=false"
})
class G3WebTest {
    @LocalServerPort
    int port;

    @MockitoBean
    UserAccounts accounts;

    @Test
    void registersAndRestoresSeparateCookieSessionsThroughTheRealSecurityChain() throws Exception {
        String code = "g3_r01_a";
        String password = UUID.randomUUID().toString();
        var learner = new Actor(17, code, Role.LEARNER, true);
        when(accounts.insert(eq(code), anyString(), eq(Role.LEARNER))).thenAnswer(call -> {
            when(accounts.findByCode(code)).thenReturn(Optional.of(new UserAccount(learner, call.getArgument(1))));
            return learner;
        });
        when(accounts.findActorById(learner.id())).thenReturn(Optional.of(learner));

        var web = new G3Web(port);
        var first = web.learner(code, password);
        var second = web.existing(code, password);
        assertEquals(learner.id(), first.userId());
        assertEquals(learner.id(), second.userId());
        assertEquals(code, first.get("/users/me").requireStatus(200).path("accountCode").asText());
        web.anonymous().get("/users/me").requireError(401, "UNAUTHENTICATED");
        first.postWithoutCsrf("/auth/logout", null, "{}").requireError(403, "CSRF_INVALID");
        assertTrue(first.post("/auth/logout", null, "{}").requireStatus(200).path("loggedOut").asBoolean());
        first.get("/users/me").requireError(401, "UNAUTHENTICATED");
        assertEquals(code, second.get("/users/me").requireStatus(200).path("accountCode").asText());
    }

    @Test
    void deadlineIncludesReadingTheResponseBody() throws Exception {
        var responseStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/health", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                responseStarted.countDown();
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            var client = new G3Web(server.getAddress().getPort(), Duration.ofSeconds(2)).anonymous();
            var failure = assertThrows(G3Web.TransportFailure.class, () -> client.get("/health"));
            assertEquals(0, responseStarted.getCount());
            assertTrue(failure.deadlineExceeded());
        } finally {
            release.countDown();
            server.stop(0);
        }
    }
}
