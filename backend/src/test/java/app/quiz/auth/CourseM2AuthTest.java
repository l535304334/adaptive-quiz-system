package app.quiz.auth;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CourseM2AuthTest {
    @Test
    void courseRegistrationIsClosedNormallyAndFixtureCodesBoundAnExplicitBootstrap() {
        var accounts = mock(UserAccounts.class);
        var encoder = mock(PasswordEncoder.class);
        when(encoder.encode(anyString())).thenReturn("synthetic-password-hash");
        String password = "not-a-real-user-password";
        var closed = new AuthService(accounts, encoder, "course-m2", false);
        assertThatThrownBy(() -> closed.register("m2_learner_01", password)).isInstanceOf(RuntimeException.class);
        var fixture = new AuthService(accounts, encoder, "course-m2", true);
        assertThatThrownBy(() -> fixture.register("m2_learner_11", password)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> fixture.register("other_learner", password)).isInstanceOf(RuntimeException.class);
        verifyNoInteractions(accounts);
        fixture.register("m2_learner_10", password);
        verify(accounts).insert("m2_learner_10", "synthetic-password-hash", Role.LEARNER);
    }
}
