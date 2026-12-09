package app.quiz.auth;

import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import static app.quiz.auth.ApiResponses.ApiProblem.INTERNAL_ERROR;
import static app.quiz.auth.ApiResponses.ApiProblem.INVALID_REQUEST;

@RestControllerAdvice(assignableTypes = AuthController.class)
class AuthErrors {
    @ExceptionHandler(ApiResponses.Rejected.class)
    ResponseEntity<ApiResponses.Failure> rejected(ApiResponses.Rejected failure) {
        return ApiResponses.failure(failure.problem());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, HttpMediaTypeNotSupportedException.class})
    ResponseEntity<ApiResponses.Failure> malformed() {
        return ApiResponses.failure(INVALID_REQUEST);
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ApiResponses.Failure> unavailable() {
        return ApiResponses.failure(INTERNAL_ERROR);
    }
}
