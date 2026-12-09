package app.quiz.practice;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class G3RunGateTest {
    @Test
    void ordinaryTestExecutionCannotSelectEitherWritingPhase() {
        assertThat(G3RunGate.select(null, Map.of())).isEmpty();
        assertThat(G3RunGate.select("phase1", Map.of())).isEmpty();
        assertThat(G3RunGate.select("phase2", Map.of("QUIZ_G3_WRITE_APPROVAL", "g3-r01:phase1"))).isEmpty();
    }

    @Test
    void requiresTheExactRunAndPhase() {
        assertThat(G3RunGate.select("phase1", Map.of("QUIZ_G3_WRITE_APPROVAL", "g3-r01:phase1")))
                .contains(G3RunGate.PHASE1);
        assertThat(G3RunGate.select("phase2", Map.of("QUIZ_G3_WRITE_APPROVAL", "g3-r01:phase2")))
                .contains(G3RunGate.PHASE2);
        assertThatThrownBy(() -> G3RunGate.select("all", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
