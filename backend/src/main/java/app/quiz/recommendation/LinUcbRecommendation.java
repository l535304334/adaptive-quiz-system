package app.quiz.recommendation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.apache.commons.math3.linear.DecompositionSolver;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

@Component
final class LinUcbRecommendation implements PracticeRecommendation {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final String FEATURE_VERSION = "context-v1";
    private static final String POLICY_VERSION = "linucb-v1";
    private static final String REWARD_VERSION = "challenge-v1";
    private static final int GLOBAL_WINDOW = 20;
    private static final int CHAPTER_WINDOW = 5;
    private static final double TIE_TOLERANCE = 1e-9;
    private static final Comparator<Event> RECENT_FIRST =
            Comparator.comparing(Event::submittedAt).thenComparingLong(Event::id).reversed();
    private static final Comparator<Candidate> QUESTION_ORDER = Comparator.comparingLong(Candidate::issuedCount)
            .thenComparing(Candidate::lastIssuedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(Candidate::code);

    @Override
    public IssuePlan planIssue(IssueInput input) {
        var history = new History(input);
        if (input.candidates().isEmpty()) throw new NumericalFailure("Missing eligible question");
        var byChapter = new HashMap<Long, List<Candidate>>();
        for (Candidate candidate : input.candidates()) {
            parseDifficulty(candidate.difficulty());
            if (candidate.issuedCount() < 0 || (candidate.issuedCount() == 0) != (candidate.lastIssuedAt() == null)
                    || candidate.lastIssuedAt() != null && candidate.lastIssuedAt().isAfter(input.issuedAt())) {
                throw new NumericalFailure("Invalid question exposure");
            }
            byChapter.computeIfAbsent(candidate.chapterId(), unused -> new ArrayList<>()).add(candidate);
        }

        List<Arm> arms = new ArrayList<>();
        Arm selected;
        if ("SMART".equals(input.mode())) {
            for (var entry : byChapter.entrySet()) {
                long chapter = entry.getKey();
                var features = history.features(chapter);
                Difficulty target = difficulty(history.total(chapter).attempts(), features[3]);
                Candidate question = chooseQuestion(entry.getValue(), target);
                State state = state(input.models().get(chapter));
                arms.add(new Arm(question, target, features, state.version(), history.exposures.getOrDefault(chapter, 0L),
                        LinUcbMath.score(state.solver(), state.b(), features)));
            }
            arms.sort(Comparator.comparing(arm -> arm.question().chapterCode()));
            double highest = arms.stream().mapToDouble(Arm::score).max().orElseThrow();
            selected = arms.stream().filter(arm -> tied(arm.score(), highest))
                    .min(Comparator.comparingLong(Arm::smartIssueCount).thenComparing(arm -> arm.question().chapterCode()))
                    .orElseThrow();
        } else {
            Candidate question = input.candidates().stream().min(QUESTION_ORDER).orElseThrow();
            Difficulty target = switch (input.mode()) {
                case "SPECIAL" -> parseDifficulty(input.scope().path("difficulty").textValue());
                case "WRONG" -> null;
                default -> throw new NumericalFailure("Unknown practice mode");
            };
            if (target != null && (!question.chapterCode().equals(input.scope().path("chapterCode").textValue())
                    || !question.difficulty().equals(target.name()))) {
                throw new NumericalFailure("Special question does not match scope");
            }
            State state = state(input.models().get(question.chapterId()));
            selected = new Arm(question, target, history.features(question.chapterId()), state.version(), 0, 0);
        }
        return snapshots(input, selected, arms);
    }

    @Override
    public ModelDelta planUpdate(Model current, IssuedContext issued, boolean correct) {
        var snapshot = issued.contextSnapshot();
        if (snapshot == null || !snapshot.path("schemaVersion").isIntegralNumber()
                || !snapshot.path("schemaVersion").canConvertToInt()
                || snapshot.path("schemaVersion").intValue() != 1
                || !FEATURE_VERSION.equals(snapshot.path("featureVersion").textValue())
                || !POLICY_VERSION.equals(issued.policyVersion())) {
            throw new NumericalFailure("Unknown issued context version");
        }
        double[] x = LinUcbMath.vector(snapshot.path("x"));
        JsonNode qBefore = snapshot.path("qBefore");
        if (x[0] != 1 || !qBefore.isNumber() || qBefore.doubleValue() != x[3]) {
            throw new NumericalFailure("Issued features do not match the reward snapshot");
        }
        for (double value : x) {
            if (value < 0 || value > 1) throw new NumericalFailure("Issued feature out of range");
        }
        State state = state(current);
        double d = parseDifficulty(issued.actualDifficulty()).rewardValue;
        double challenge = .35 * d + .65 * (1 - Math.abs(d - x[3]));
        double reward = correct ? .70 + .30 * challenge : 0;
        double[][] a = state.a();
        double[] b = state.b();
        for (int i = 0; i < x.length; i++) {
            if (correct) b[i] = LinUcbMath.finite(b[i] + reward * x[i]);
            for (int j = 0; j <= i; j++) {
                double value = LinUcbMath.finite(a[i][j] + x[i] * x[j]);
                a[i][j] = a[j][i] = value;
            }
        }
        LinUcbMath.factor(a);
        var matrix = JSON.arrayNode();
        for (double[] row : a) {
            matrix.add(LinUcbMath.array(row));
        }
        return new ModelDelta(state.version(), state.version() + 1, FEATURE_VERSION, POLICY_VERSION,
                matrix, LinUcbMath.array(b), challenge, reward, REWARD_VERSION);
    }

    private static State state(Model stored) {
        if (stored == null) {
            double[][] identity = LinUcbMath.identity();
            return new State(0, identity, new double[LinUcbMath.DIMENSIONS], LinUcbMath.factor(identity));
        }
        if (!FEATURE_VERSION.equals(stored.featureVersion()) || !POLICY_VERSION.equals(stored.policyVersion())
                || stored.version() < 0 || stored.version() == Long.MAX_VALUE || stored.version() != stored.effectiveUpdates()) {
            throw new NumericalFailure("Unknown model version or inconsistent update count");
        }
        double[][] a = LinUcbMath.matrix(stored.matrix());
        return new State(stored.version(), a, LinUcbMath.vector(stored.vector()), LinUcbMath.factor(a));
    }

    private static IssuePlan snapshots(IssueInput input, Arm selected, List<Arm> arms) {
        Candidate question = selected.question();
        var context = JSON.objectNode().put("schemaVersion", 1).put("featureVersion", FEATURE_VERSION)
                .put("asOf", input.issuedAt().toString()).put("qBefore", selected.features()[3]);
        context.set("x", LinUcbMath.array(selected.features()));
        context.putObject("parameters").put("recent_global_window", GLOBAL_WINDOW).put("recent_arm_window", CHAPTER_WINDOW)
                .put("prior_mu", .5).put("prior_kappa", 4).put("count_scale", 10)
                .put("elapsed_days_scale", 3).put("unseen_arm_elapsed_feature", .5);

        var details = JSON.objectNode().put("schemaVersion", 1).put("policyVersion", POLICY_VERSION)
                .put("mode", input.mode()).put("chosenChapter", question.chapterCode()).put("modelVersion", selected.modelVersion())
                .put("targetDifficulty", selected.target() == null ? null : selected.target().name())
                .put("actualDifficulty", question.difficulty());
        details.putObject("questionOrderEvidence").put("questionCode", question.code())
                .put("actualDifficulty", question.difficulty()).put("issuedCount", question.issuedCount())
                .put("lastIssuedAt", question.lastIssuedAt() == null ? null : question.lastIssuedAt().toString());
        var scores = details.putArray("eligibleArms");
        for (Arm arm : arms) {
            scores.addObject().put("chapterCode", arm.question().chapterCode()).put("score", arm.score())
                    .put("modelVersion", arm.modelVersion()).put("smartIssueCount", arm.smartIssueCount())
                    .set("x", LinUcbMath.array(arm.features()));
        }
        return new IssuePlan(question.id(), question.revision(), context, details);
    }

    private static Candidate chooseQuestion(List<Candidate> questions, Difficulty target) {
        return questions.stream().min(Comparator
                .comparingInt((Candidate q) -> Math.abs(Difficulty.valueOf(q.difficulty()).ordinal() - target.ordinal()))
                .thenComparingInt(q -> Difficulty.valueOf(q.difficulty()).ordinal()).thenComparing(QUESTION_ORDER))
                .orElseThrow();
    }

    private static boolean tied(double score, double highest) {
        return Math.abs(score - highest) <= TIE_TOLERANCE * Math.max(1, Math.max(Math.abs(score), Math.abs(highest)));
    }

    private static Difficulty difficulty(long attempts, double chapterRate) {
        if (attempts < CHAPTER_WINDOW) return Difficulty.MEDIUM;
        if (chapterRate < .40) return Difficulty.EASY;
        return chapterRate >= .70 ? Difficulty.HARD : Difficulty.MEDIUM;
    }

    private static Difficulty parseDifficulty(String value) {
        if (value == null) throw new NumericalFailure("Missing difficulty");
        try {
            return Difficulty.valueOf(value);
        } catch (IllegalArgumentException invalid) {
            throw new NumericalFailure("Unrecognized difficulty", invalid);
        }
    }

    private enum Difficulty {
        EASY(.25), MEDIUM(.50), HARD(.75);

        private final double rewardValue;

        Difficulty(double rewardValue) {
            this.rewardValue = rewardValue;
        }
    }

    private record State(long version, double[][] a, double[] b, DecompositionSolver solver) {}
    private record Arm(Candidate question, Difficulty target, double[] features, long modelVersion,
                       long smartIssueCount, double score) {}

    private static final class History {
        private final Instant asOf;
        private final List<Event> latest;
        private final HashMap<Long, Totals> totals = new HashMap<>();
        private final HashMap<Long, Long> exposures = new HashMap<>();
        private final double globalRate;
        private final double recentGlobalRate;

        private History(IssueInput input) {
            asOf = input.issuedAt();
            for (Event event : input.attempts()) {
                if (event.submittedAt() == null || event.submittedAt().isAfter(asOf)) {
                    throw new NumericalFailure("Invalid or future history event");
                }
            }
            latest = input.attempts().stream().sorted(RECENT_FIRST).toList();
            long attempts = 0;
            long correct = 0;
            for (Totals total : input.totals()) {
                if (total.attempts() < 0 || total.correct() < 0 || total.correct() > total.attempts()
                        || total.attempts() > Long.MAX_VALUE - attempts || totals.putIfAbsent(total.chapterId(), total) != null) {
                    throw new NumericalFailure("Invalid attempt totals");
                }
                attempts += total.attempts();
                correct += total.correct();
            }
            for (Exposure exposure : input.smartExposure()) {
                if (exposure.count() < 0 || exposure.lastIssuedAt() != null && exposure.lastIssuedAt().isAfter(asOf)
                        || exposures.putIfAbsent(exposure.chapterId(), exposure.count()) != null) {
                    throw new NumericalFailure("Invalid smart exposure");
                }
            }
            globalRate = rate(correct, attempts);
            recentGlobalRate = rate(latest.stream().limit(GLOBAL_WINDOW).toList());
        }

        private Totals total(long chapter) {
            return totals.getOrDefault(chapter, new Totals(chapter, 0, 0));
        }

        private double[] features(long chapter) {
            var total = total(chapter);
            var recentChapter = latest.stream().filter(event -> event.chapterId() == chapter).limit(CHAPTER_WINDOW).toList();
            return new double[]{1., globalRate, recentGlobalRate, rate(total.correct(), total.attempts()),
                    total.attempts() / (total.attempts() + 10.), rate(recentChapter), elapsed(recentChapter)};
        }

        private double elapsed(List<Event> events) {
            if (events.isEmpty()) return .5;
            Duration duration = Duration.between(events.get(0).submittedAt(), asOf);
            double days = (duration.getSeconds() + duration.getNano() * 1e-9) / 86400.;
            return days / (days + 3);
        }

        private static double rate(List<Event> events) {
            return rate(events.stream().filter(Event::correct).count(), events.size());
        }

        private static double rate(long correct, long attempts) {
            return (correct + 2.) / (attempts + 4.);
        }
    }
}
