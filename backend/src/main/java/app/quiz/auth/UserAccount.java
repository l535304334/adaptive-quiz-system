package app.quiz.auth;

public record UserAccount(Actor actor, String passwordHash) {
    @Override
    public String toString() {
        return "UserAccount[actor=" + actor + "]";
    }
}
