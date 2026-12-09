package app.quiz.auth;

import app.quiz.shared.CourseDatabaseTarget;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.UUID;

import static app.quiz.auth.ApiResponses.ApiProblem.ACCOUNT_EXISTS;
import static app.quiz.auth.ApiResponses.ApiProblem.INVALID_ACCOUNT;
import static app.quiz.auth.ApiResponses.ApiProblem.INVALID_CREDENTIALS;

@Service
class AuthService {
    private final UserAccounts accounts;
    private final PasswordEncoder passwords;
    private final String dummyHash;
    private final boolean m2;
    private final boolean m2RegistrationEnabled;

    AuthService(UserAccounts accounts, PasswordEncoder passwords, @Value("${QUIZ_DB_PROFILE:}") String profile,
                @Value("${QUIZ_M2_REGISTER_SYNTHETIC:false}") boolean m2RegistrationEnabled) {
        this.accounts = accounts;
        this.passwords = passwords;
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
        this.m2 = CourseDatabaseTarget.M2_PROFILE.equals(profile);
        this.m2RegistrationEnabled = m2RegistrationEnabled;
    }

    Actor register(String accountCode, String password) {
        if (!AccountRules.validCode(accountCode) || !AccountRules.validPassword(password)) {
            throw INVALID_ACCOUNT.reject();
        }
        if (m2 && (!m2RegistrationEnabled || !accountCode.matches("m2_learner_(0[1-9]|10)"))) {
            throw ApiResponses.ApiProblem.FORBIDDEN.reject();
        }
        try {
            return accounts.insert(accountCode, passwords.encode(password), Role.LEARNER);
        } catch (DuplicateKeyException duplicate) {
            throw ACCOUNT_EXISTS.reject();
        }
    }

    Actor authenticate(String accountCode, String password) {
        if (!AccountRules.validCode(accountCode) || !AccountRules.validPassword(password)) {
            throw INVALID_CREDENTIALS.reject();
        }
        UserAccount account = accounts.findByCode(accountCode).orElse(null);
        boolean matches = passwords.matches(password, account == null ? dummyHash : account.passwordHash());
        if (account == null || !matches || !account.actor().enabled()) {
            throw INVALID_CREDENTIALS.reject();
        }
        return account.actor();
    }
}
