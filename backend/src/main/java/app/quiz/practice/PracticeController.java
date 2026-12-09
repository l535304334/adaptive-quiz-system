package app.quiz.practice;

import app.quiz.auth.Actor;
import app.quiz.practice.PracticeCommand.Type;
import app.quiz.recommendation.PracticeRecommendation.NumericalFailure;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.UUID;

import static app.quiz.practice.PracticeDeadlineFilter.deadline;

@RestController
@RequestMapping(path = "/api/v1/practice/sessions", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(name = "QUIZ_PRACTICE_DB_ENABLED", havingValue = "true")
class PracticeController {
    private static final Logger LOG = LoggerFactory.getLogger(PracticeController.class);
    private final PracticeService service;

    PracticeController(PracticeService service) {
        this.service = service;
    }

    @PostMapping
    ResponseEntity<Success> start(@AuthenticationPrincipal Actor actor, HttpServletRequest request) throws IOException {
        return execute(actor, Type.START, 0, 0, request);
    }

    @PostMapping("/{sid}/items")
    ResponseEntity<Success> issue(@AuthenticationPrincipal Actor actor, @PathVariable String sid,
                                  HttpServletRequest request) throws IOException {
        return execute(actor, Type.ISSUE, PracticeCommand.id(sid), 0, request);
    }

    @PostMapping("/{sid}/items/{iid}/answers")
    ResponseEntity<Success> submit(@AuthenticationPrincipal Actor actor, @PathVariable String sid,
                                   @PathVariable String iid, HttpServletRequest request) throws IOException {
        return execute(actor, Type.SUBMIT, PracticeCommand.id(sid), PracticeCommand.id(iid), request);
    }

    @PostMapping("/{sid}/items/{iid}/skip")
    ResponseEntity<Success> skip(@AuthenticationPrincipal Actor actor, @PathVariable String sid,
                                 @PathVariable String iid, HttpServletRequest request) throws IOException {
        return execute(actor, Type.SKIP, PracticeCommand.id(sid), PracticeCommand.id(iid), request);
    }

    @PostMapping("/{sid}/end")
    ResponseEntity<Success> end(@AuthenticationPrincipal Actor actor, @PathVariable String sid,
                                HttpServletRequest request) throws IOException {
        return execute(actor, Type.END, PracticeCommand.id(sid), 0, request);
    }

    @GetMapping("/active")
    ResponseEntity<Success> active(@AuthenticationPrincipal Actor actor, HttpServletRequest request) {
        return success(200, service.recover(actor, null, deadline(request)));
    }

    @GetMapping("/{sid}")
    ResponseEntity<Success> recover(@AuthenticationPrincipal Actor actor, @PathVariable String sid,
                                    HttpServletRequest request) {
        return success(200, service.recover(actor, PracticeCommand.id(sid), deadline(request)));
    }

    private ResponseEntity<Success> execute(Actor actor, Type type, long sid, long iid, HttpServletRequest request)
            throws IOException {
        String contentType = request.getContentType();
        try {
            if (contentType == null || !MediaType.APPLICATION_JSON.includes(MediaType.parseMediaType(contentType))) {
                throw PracticeFailure.invalid();
            }
        } catch (org.springframework.http.InvalidMediaTypeException malformed) {
            throw PracticeFailure.invalid();
        }
        var headers = request.getHeaders("Idempotency-Key");
        String key = headers.hasMoreElements() ? headers.nextElement() : null;
        if (headers.hasMoreElements()) {
            throw PracticeFailure.invalid();
        }
        PracticeCommand command = PracticeCommand.parse(type, sid, iid, key, request.getInputStream());
        PracticeService.Result result = service.execute(actor, command, deadline(request));
        return success(result.status(), result.data());
    }

    private static ResponseEntity<Success> success(int status, Object data) {
        return ResponseEntity.status(status).header("Cache-Control", "no-store")
                .body(new Success(data, UUID.randomUUID().toString()));
    }

    @ExceptionHandler(PracticeFailure.class)
    ResponseEntity<Failure> failure(PracticeFailure failure) {
        String requestId = UUID.randomUUID().toString();
        if (failure.getCause() instanceof NumericalFailure numerical) {
            LOG.warn("Practice request failed, code={}, requestId={}, numericalReason={}",
                    failure.code, requestId, numerical.getMessage());
        } else if (failure.status >= 500) {
            LOG.warn("Practice request failed, code={}, requestId={}", failure.code, requestId);
        }
        return ResponseEntity.status(failure.status).header("Cache-Control", "no-store")
                .body(new Failure(new ErrorBody(failure.code, failure.getMessage()), requestId));
    }

    @ExceptionHandler(IOException.class)
    ResponseEntity<Failure> malformed() {
        return failure(PracticeFailure.invalid());
    }

    @ExceptionHandler(RuntimeException.class)
    ResponseEntity<Failure> internal() {
        return failure(PracticeFailure.internal());
    }

    record Success(Object data, String requestId) {}
    record Failure(ErrorBody error, String requestId) {}
    record ErrorBody(String code, String message) {}
}
