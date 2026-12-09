package app.quiz.records;

import app.quiz.auth.Actor;
import app.quiz.practice.PracticeDeadlineFilter;
import app.quiz.practice.PracticeFailure;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping(path = "/api/v1/learning", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(name = "QUIZ_PRACTICE_DB_ENABLED", havingValue = "true")
class LearningRecordsController {
    private static final Logger LOG = LoggerFactory.getLogger(LearningRecordsController.class);
    private final LearningQueries queries;

    LearningRecordsController(LearningQueries queries) {
        this.queries = queries;
    }

    @GetMapping("/history")
    ResponseEntity<Success> history(@AuthenticationPrincipal Actor actor, HttpServletRequest request) {
        Map<String, String[]> parameters = parameters(request, Set.of("page", "pageSize", "sessionId"));
        Long session = parameters.containsKey("sessionId") ? positive(parameters.get("sessionId")[0]) : null;
        return success(queries.history(actor, session, page(parameters), pageSize(parameters),
                PracticeDeadlineFilter.deadline(request)));
    }

    @GetMapping("/mistakes")
    ResponseEntity<Success> mistakes(@AuthenticationPrincipal Actor actor, HttpServletRequest request) {
        Map<String, String[]> parameters = parameters(request, Set.of("page", "pageSize"));
        return success(queries.mistakes(actor, page(parameters), pageSize(parameters), PracticeDeadlineFilter.deadline(request)));
    }

    @GetMapping("/chapter-stats")
    ResponseEntity<Success> chapterStats(@AuthenticationPrincipal Actor actor, HttpServletRequest request) {
        parameters(request, Set.of());
        return success(queries.chapterStats(actor, PracticeDeadlineFilter.deadline(request)));
    }

    private static Map<String, String[]> parameters(HttpServletRequest request, Set<String> allowed) {
        Map<String, String[]> parameters = request.getParameterMap();
        if (!allowed.containsAll(parameters.keySet()) || parameters.values().stream().anyMatch(values -> values.length != 1)) {
            throw PracticeFailure.invalid();
        }
        return parameters;
    }

    private static int page(Map<String, String[]> parameters) {
        return number(parameters, "page", 1, Integer.MAX_VALUE);
    }

    private static int pageSize(Map<String, String[]> parameters) {
        return number(parameters, "pageSize", 20, 100);
    }

    private static int number(Map<String, String[]> parameters, String name, int fallback, int max) {
        String[] values = parameters.get(name);
        if (values == null) {
            return fallback;
        }
        long result = positive(values[0]);
        if (result > max) {
            throw PracticeFailure.invalid();
        }
        return (int) result;
    }

    private static long positive(String value) {
        if (value.matches("[1-9][0-9]{0,18}")) {
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException ignored) {
                throw PracticeFailure.invalid();
            }
        }
        throw PracticeFailure.invalid();
    }

    private static ResponseEntity<Success> success(Object data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Success(data, UUID.randomUUID().toString()));
    }

    @ExceptionHandler(PracticeFailure.class)
    ResponseEntity<Failure> failure(PracticeFailure failure) {
        String requestId = UUID.randomUUID().toString();
        if (failure.status() >= 500) {
            LOG.warn("Learning query failed, code={}, requestId={}", failure.code(), requestId);
        }
        return ResponseEntity.status(failure.status()).cacheControl(CacheControl.noStore())
                .body(new Failure(new ErrorBody(failure.code(), failure.getMessage()), requestId));
    }

    @ExceptionHandler(RuntimeException.class)
    ResponseEntity<Failure> internal() {
        return failure(PracticeFailure.internal());
    }

    record Success(Object data, String requestId) {}
    record Failure(ErrorBody error, String requestId) {}
    record ErrorBody(String code, String message) {}
}
