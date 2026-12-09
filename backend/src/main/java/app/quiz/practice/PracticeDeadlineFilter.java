package app.quiz.practice;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnProperty(name = "QUIZ_PRACTICE_DB_ENABLED", havingValue = "true")
public class PracticeDeadlineFilter extends OncePerRequestFilter {
    static final String DEADLINE = PracticeDeadlineFilter.class.getName() + ".deadline";

    public static long deadline(HttpServletRequest request) {
        if (request.getAttribute(DEADLINE) instanceof Long value) {
            return value;
        }
        throw PracticeFailure.internal();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String apiPrefix = request.getContextPath() + "/api/v1/";
        String uri = request.getRequestURI();
        return !uri.startsWith(apiPrefix + "practice/") && !uri.startsWith(apiPrefix + "learning/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        request.setAttribute(DEADLINE, System.nanoTime() + PracticeTransactions.REQUEST_NANOS);
        chain.doFilter(request, response);
    }
}
