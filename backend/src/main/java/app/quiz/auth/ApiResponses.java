package app.quiz.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.util.UUID;

final class ApiResponses {
    private static final Logger LOG = LoggerFactory.getLogger(ApiResponses.class);
    private ApiResponses() {
    }

    static <T> ResponseEntity<Success<T>> success(HttpStatus status, T data) {
        return ResponseEntity.status(status).body(new Success<>(data, requestId()));
    }

    static ResponseEntity<Failure> failure(ApiProblem problem) {
        return ResponseEntity.status(problem.status()).body(failureBody(problem));
    }

    static void write(ObjectMapper mapper, HttpServletResponse response, ApiProblem problem) throws IOException {
        response.setStatus(problem.status().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        mapper.writeValue(response.getOutputStream(), failureBody(problem));
    }

    private static Failure failureBody(ApiProblem problem) {
        Failure body = new Failure(new ErrorBody(problem.name(), problem.message), requestId());
        if (problem == ApiProblem.INTERNAL_ERROR) {
            LOG.warn("Authentication operation failed, requestId={}", body.requestId());
        }
        return body;
    }

    private static String requestId() {
        return UUID.randomUUID().toString();
    }

    record Success<T>(T data, String requestId) {
    }

    record Failure(ErrorBody error, String requestId) {
    }

    record ErrorBody(String code, String message) {
    }

    enum ApiProblem {
        INVALID_REQUEST(HttpStatus.BAD_REQUEST, "Invalid request"),
        INVALID_ACCOUNT(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid account code or password"),
        ACCOUNT_EXISTS(HttpStatus.CONFLICT, "Account already exists"),
        INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "Invalid credentials"),
        UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "Authentication required"),
        FORBIDDEN(HttpStatus.FORBIDDEN, "Access denied"),
        CSRF_INVALID(HttpStatus.FORBIDDEN, "Invalid CSRF token"),
        RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found"),
        INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Request could not be completed");

        private final HttpStatus status;
        private final String message;

        ApiProblem(HttpStatus status, String message) {
            this.status = status;
            this.message = message;
        }

        HttpStatus status() {
            return status;
        }

        Rejected reject() {
            return new Rejected(this);
        }
    }

    static final class Rejected extends RuntimeException {
        private final ApiProblem problem;

        private Rejected(ApiProblem problem) {
            super(problem.name());
            this.problem = problem;
        }

        ApiProblem problem() {
            return problem;
        }
    }
}
