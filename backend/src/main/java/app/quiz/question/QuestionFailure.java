package app.quiz.question;

final class QuestionFailure extends RuntimeException {
    enum Kind {
        BAD_REQUEST(400, "INVALID_REQUEST", "Invalid request"),
        UNAUTHENTICATED(401, "UNAUTHENTICATED", "Authentication required"),
        FORBIDDEN(403, "FORBIDDEN", "Access denied"),
        NOT_FOUND(404, "RESOURCE_NOT_FOUND", "Resource not found"),
        REVISION_CONFLICT(409, "REVISION_CONFLICT", "Question revision has changed"),
        INVALID_QUESTION(422, "INVALID_QUESTION", "Question or review data is invalid"),
        INTERNAL(500, "INTERNAL_ERROR", "Request could not be completed");

        final int status;
        final String code;
        final String message;

        Kind(int status, String code, String message) {
            this.status = status;
            this.code = code;
            this.message = message;
        }

        QuestionFailure reject() {
            return new QuestionFailure(this);
        }
    }

    final Kind kind;

    private QuestionFailure(Kind kind) {
        super(kind.code);
        this.kind = kind;
    }
}
