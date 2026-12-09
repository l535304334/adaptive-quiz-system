package app.quiz.auth;

import java.util.Optional;

public interface UserAccounts {
    Optional<UserAccount> findByCode(String accountCode);

    Optional<Actor> findActorById(long id);

    Actor insert(String accountCode, String passwordHash, Role role);
}
