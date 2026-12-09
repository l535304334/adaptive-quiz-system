package app.quiz.auth;

public record Actor(long id, String accountCode, Role role, boolean enabled) {
}
