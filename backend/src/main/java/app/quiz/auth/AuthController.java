package app.quiz.auth;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import static app.quiz.auth.ApiResponses.ApiProblem.INVALID_REQUEST;
import static app.quiz.auth.ApiResponses.success;

@RestController
@RequestMapping("/api/v1")
class AuthController {
    private final AuthService auth;
    private final HttpSessionSecurityContextRepository contexts;
    private final HttpSessionCsrfTokenRepository tokens;
    private final Clock clock;

    AuthController(AuthService auth, HttpSessionSecurityContextRepository contexts,
                   HttpSessionCsrfTokenRepository tokens, Clock clock) {
        this.auth = auth;
        this.contexts = contexts;
        this.tokens = tokens;
        this.clock = clock;
    }

    @GetMapping("/auth/csrf")
    ResponseEntity<ApiResponses.Success<CsrfView>> csrf(CsrfToken token) {
        return success(HttpStatus.OK, new CsrfView(token.getToken(), token.getHeaderName(), token.getParameterName()));
    }

    @PostMapping("/auth/register")
    ResponseEntity<ApiResponses.Success<ActorView>> register(@RequestBody JsonNode body) {
        Credentials credentials = credentials(body);
        return success(HttpStatus.CREATED, ActorView.from(auth.register(credentials.accountCode(), credentials.password())));
    }

    @PostMapping("/auth/login")
    ResponseEntity<ApiResponses.Success<ActorView>> login(@RequestBody JsonNode body, HttpServletRequest request,
                                                         HttpServletResponse response) {
        Credentials credentials = credentials(body);
        Actor actor = auth.authenticate(credentials.accountCode(), credentials.password());

        HttpSession session = request.getSession();
        request.changeSessionId();
        Instant now = clock.instant();
        session.setAttribute(SessionGuard.LOGGED_IN_AT, now);
        session.setAttribute(SessionGuard.LAST_ACTIVE_AT, now);
        session.setMaxInactiveInterval((int) SessionGuard.IDLE_LIMIT.toSeconds());
        tokens.saveToken(null, request, response);

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role().name()))));
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
        return success(HttpStatus.OK, ActorView.from(actor));
    }

    @PostMapping("/auth/logout")
    ResponseEntity<ApiResponses.Success<LogoutView>> logout(@RequestBody JsonNode body,
                                                           HttpServletRequest request, HttpServletResponse response,
                                                           Authentication authentication) {
        if (!body.isObject() || !body.isEmpty()) {
            throw INVALID_REQUEST.reject();
        }
        SecurityContextLogoutHandler logout = new SecurityContextLogoutHandler();
        logout.setSecurityContextRepository(contexts);
        logout.logout(request, response, authentication);
        return success(HttpStatus.OK, new LogoutView(true));
    }

    @GetMapping("/users/me")
    ResponseEntity<ApiResponses.Success<ActorView>> me(Authentication authentication) {
        return success(HttpStatus.OK, ActorView.from((Actor) authentication.getPrincipal()));
    }

    private static Credentials credentials(JsonNode body) {
        if (!body.isObject() || body.size() != 2 || !body.path("accountCode").isTextual()
                || !body.path("password").isTextual()) {
            throw INVALID_REQUEST.reject();
        }
        return new Credentials(body.get("accountCode").textValue(), body.get("password").textValue());
    }

    private record Credentials(String accountCode, String password) {
        @Override
        public String toString() {
            return "Credentials[redacted]";
        }
    }

    record ActorView(String userId, String accountCode, Role role) {
        static ActorView from(Actor actor) {
            return new ActorView(Long.toString(actor.id()), actor.accountCode(), actor.role());
        }
    }

    record CsrfView(String token, String headerName, String parameterName) {
    }

    record LogoutView(boolean loggedOut) {
    }
}
