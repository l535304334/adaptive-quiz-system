package app.quiz.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.WebUtils;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import static app.quiz.auth.ApiResponses.ApiProblem.INTERNAL_ERROR;
import static app.quiz.auth.ApiResponses.ApiProblem.UNAUTHENTICATED;

final class SessionGuard extends OncePerRequestFilter {
    static final String LOGGED_IN_AT = SessionGuard.class.getName() + ".loggedInAt";
    static final String LAST_ACTIVE_AT = SessionGuard.class.getName() + ".lastActiveAt";
    static final Duration IDLE_LIMIT = Duration.ofMinutes(30);
    static final Duration ABSOLUTE_LIMIT = Duration.ofHours(12);

    private final UserAccounts accounts;
    private final Clock clock;
    private final ObjectMapper mapper;

    SessionGuard(UserAccounts accounts, Clock clock, ObjectMapper mapper) {
        this.accounts = accounts;
        this.clock = clock;
        this.mapper = mapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return "GET".equals(request.getMethod())
                && (request.getContextPath() + "/api/v1/health").equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Actor actor)) {
            chain.doFilter(request, response);
            return;
        }

        HttpSession session = request.getSession(false);
        Instant now = clock.instant();
        try {
            if (session == null || expired(session, now)
                    || accounts.findActorById(actor.id()).filter(Actor::enabled).filter(actor::equals).isEmpty()) {
                new SecurityContextLogoutHandler().logout(request, response, authentication);
                ApiResponses.write(mapper, response, UNAUTHENTICATED);
                return;
            }
            synchronized (WebUtils.getSessionMutex(session)) {
                Instant checkedAt = clock.instant();
                if (expired(session, checkedAt)) {
                    new SecurityContextLogoutHandler().logout(request, response, authentication);
                    ApiResponses.write(mapper, response, UNAUTHENTICATED);
                    return;
                }
                Instant previousActivity = (Instant) session.getAttribute(LAST_ACTIVE_AT);
                if (checkedAt.isAfter(previousActivity)) {
                    session.setAttribute(LAST_ACTIVE_AT, checkedAt);
                }
            }
        } catch (DataAccessException failure) {
            ApiResponses.write(mapper, response, INTERNAL_ERROR);
            return;
        } catch (IllegalStateException invalidated) {
            ApiResponses.write(mapper, response, UNAUTHENTICATED);
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean expired(HttpSession session, Instant now) {
        return !(session.getAttribute(LOGGED_IN_AT) instanceof Instant login)
                || !(session.getAttribute(LAST_ACTIVE_AT) instanceof Instant activity)
                || !now.isBefore(login.plus(ABSOLUTE_LIMIT))
                || !now.isBefore(activity.plus(IDLE_LIMIT));
    }
}
