package app.quiz.practice;

public final class PracticeFailure extends RuntimeException {
    final int status;
    final String code;

    PracticeFailure(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static PracticeFailure invalid() {
        return new PracticeFailure(400, "INVALID_REQUEST", "Invalid request");
    }

    static PracticeFailure missing() {
        return new PracticeFailure(404, "RESOURCE_NOT_FOUND", "Resource not found");
    }

    static PracticeFailure conflict(String code) {
        return new PracticeFailure(409, code, "Command conflicts with the current resource or key");
    }

    public static PracticeFailure internal() {
        return new PracticeFailure(500, "INTERNAL_ERROR", "Request could not be completed");
    }

    static PracticeFailure retryable() {
        return new PracticeFailure(503, "COMMAND_RETRYABLE", "Retry with the same key and request");
    }

    static PracticeFailure unknown() {
        return new PracticeFailure(503, "COMMAND_OUTCOME_UNKNOWN", "Recover using the same key and request");
    }

    static PracticeFailure candidateChanged() {
        return new PracticeFailure(503, "CANDIDATE_CHANGED", "Eligible question changed");
    }
}
