package app.quiz.practice;

import java.util.Map;
import java.util.Optional;

enum G3RunGate {
    PHASE1("phase1"),
    PHASE2("phase2");

    private final String name;

    G3RunGate(String name) {
        this.name = name;
    }

    static Optional<G3RunGate> select(String phase, Map<String, String> environment) {
        if (phase == null) {
            return Optional.empty();
        }
        var selected = switch (phase) {
            case "phase1" -> PHASE1;
            case "phase2" -> PHASE2;
            default -> throw new IllegalArgumentException("Select exactly one G3 phase");
        };
        return ("g3-r01:" + selected.name).equals(environment.get("QUIZ_G3_WRITE_APPROVAL"))
                ? Optional.of(selected) : Optional.empty();
    }
}
