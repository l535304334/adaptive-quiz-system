package app.quiz.practice;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class G3DatabaseTest {
    @Test
    void rejectsMissingApprovalBeforeCheckingCredentials() {
        assertThatThrownBy(() -> new G3Database(Map.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("write approval");
    }

    @Test
    void rejectsPhaseTwoFixtureLoadBeforeOpeningJdbc() {
        var db = new G3Database(Map.of("QUIZ_G3_WRITE_APPROVAL", "g3-r01:phase2",
                "QUIZ_G3_PRACTICE_PASSWORD", "unused", "QUIZ_G3_AUTH_PASSWORD", "unused",
                "QUIZ_G3_FIXTURE_PASSWORD", "unused", "QUIZ_G3_READONLY_PASSWORD", "unused"));
        assertThatThrownBy(db::loadQuestions)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("phase1 approval");
    }

    @Test
    void grantsIgnorePrivilegeAndColumnOrderButDistinguishTableAndColumnRights() {
        assertThat(G3Database.privileges("SELECT (role, id, status), UPDATE (id)"))
                .isEqualTo(G3Database.privileges("UPDATE(id),SELECT(status,role,id)"))
                .isEqualTo(Map.of("SELECT", Set.of("id", "role", "status"), "UPDATE", Set.of("id")))
                .isNotEqualTo(G3Database.privileges("SELECT,UPDATE(id)"));
        assertThatThrownBy(() -> G3Database.privileges("SELECT(id),SELECT(status)"))
                .isInstanceOf(AssertionError.class);
    }
}
