package app.quiz.question;

import app.quiz.auth.Actor;
import app.quiz.auth.Role;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Set;
import java.util.UUID;

import static app.quiz.question.QuestionFailure.Kind.*;

@RestController
@RequestMapping(path = "/api/v1", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(name = "QUIZ_QUESTION_DB_ENABLED", havingValue = "true")
class QuestionController {
    private static final Logger LOG = LoggerFactory.getLogger(QuestionController.class);
    private static final Set<String> LIST_FILTERS = Set.of("page", "pageSize", "chapterId", "status");
    private final QuestionRepository repository;

    QuestionController(QuestionRepository repository) {
        this.repository = repository;
    }

    @GetMapping("/chapters")
    ResponseEntity<Success> chapters(@AuthenticationPrincipal Actor actor) {
        requireActor(actor);
        return success(200, repository.chapters());
    }

    @GetMapping("/admin/questions")
    ResponseEntity<Success> list(@AuthenticationPrincipal Actor actor, HttpServletRequest request) {
        requireAdmin(actor);
        var filters = request.getParameterMap();
        if (!LIST_FILTERS.containsAll(filters.keySet()) || filters.values().stream().anyMatch(values -> values.length != 1)) {
            throw BAD_REQUEST.reject();
        }
        String chapterId = request.getParameter("chapterId");
        String status = request.getParameter("status");
        long parsedPage = filters.containsKey("page") ? QuestionInput.id(request.getParameter("page")) : 1;
        long parsedPageSize = filters.containsKey("pageSize") ? QuestionInput.id(request.getParameter("pageSize")) : 20;
        if (parsedPage > Integer.MAX_VALUE || parsedPageSize > 100 || status != null && !QuestionInput.STATUSES.contains(status)) {
            throw BAD_REQUEST.reject();
        }
        Long chapter = chapterId == null ? null : QuestionInput.id(chapterId);
        return success(200, repository.list((int) parsedPage, (int) parsedPageSize, chapter, status));
    }

    @GetMapping("/admin/questions/{qid}")
    ResponseEntity<Success> detail(@AuthenticationPrincipal Actor actor, @PathVariable String qid) {
        requireAdmin(actor);
        return success(200, repository.detail(QuestionInput.id(qid)));
    }

    @PostMapping("/admin/questions")
    ResponseEntity<Success> add(@AuthenticationPrincipal Actor actor, HttpServletRequest request) {
        requireAdmin(actor);
        return success(201, repository.create(QuestionInput.from(QuestionInput.body(request), false)));
    }

    @PutMapping("/admin/questions/{qid}")
    ResponseEntity<Success> update(@AuthenticationPrincipal Actor actor, @PathVariable String qid, HttpServletRequest request) {
        requireAdmin(actor);
        long id = QuestionInput.id(qid);
        var body = QuestionInput.body(request);
        int revision = QuestionInput.expectedRevision(body);
        return success(200, repository.update(id, revision, QuestionInput.from(body, true)));
    }

    @PostMapping("/admin/questions/{qid}/disable")
    ResponseEntity<Success> disable(@AuthenticationPrincipal Actor actor, @PathVariable String qid, HttpServletRequest request) {
        requireAdmin(actor);
        long id = QuestionInput.id(qid);
        var body = QuestionInput.body(request);
        int revision = QuestionInput.expectedRevision(body);
        if (body.size() != 1) throw BAD_REQUEST.reject();
        return success(200, repository.disable(id, revision));
    }

    @ExceptionHandler(QuestionFailure.class)
    ResponseEntity<Failure> failure(QuestionFailure failure) {
        String requestId = UUID.randomUUID().toString();
        if (failure.kind.status >= 500) LOG.warn("Question request failed, requestId={}", requestId);
        return ResponseEntity.status(failure.kind.status).header("Cache-Control", "no-store")
                .body(new Failure(new ErrorBody(failure.kind.code, failure.kind.message), requestId));
    }

    private static void requireActor(Actor actor) {
        if (actor == null || !actor.enabled()) throw UNAUTHENTICATED.reject();
    }

    private static void requireAdmin(Actor actor) {
        requireActor(actor);
        if (actor.role() != Role.ADMIN) throw FORBIDDEN.reject();
    }

    private static ResponseEntity<Success> success(int status, Object data) {
        return ResponseEntity.status(status).header("Cache-Control", "no-store")
                .body(new Success(data, UUID.randomUUID().toString()));
    }

    record Success(Object data, String requestId) {}
    record Failure(ErrorBody error, String requestId) {}
    record ErrorBody(String code, String message) {}
}
