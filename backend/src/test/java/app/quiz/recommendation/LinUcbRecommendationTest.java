package app.quiz.recommendation;

import app.quiz.recommendation.PracticeRecommendation.Candidate;
import app.quiz.recommendation.PracticeRecommendation.Event;
import app.quiz.recommendation.PracticeRecommendation.Exposure;
import app.quiz.recommendation.PracticeRecommendation.IssueInput;
import app.quiz.recommendation.PracticeRecommendation.IssuedContext;
import app.quiz.recommendation.PracticeRecommendation.Model;
import app.quiz.recommendation.PracticeRecommendation.Totals;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class LinUcbRecommendationTest {
    private static final Instant NOW = Instant.parse("2026-11-29T05:00:00Z");
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private final PracticeRecommendation policy = new LinUcbRecommendation();

    @Test
    void coldStartUsesStableArmAndQuestionOrderingAndThenUpdatesOnWrongAnswer() {
        var questions = List.of(q(5, 2, "D", "MEDIUM"), q(3, 1, "C", "MEDIUM"), q(2, 1, "B", "MEDIUM"));
        var first = policy.planIssue(smart(questions, List.of(), List.of(), List.of(), Map.of()));
        assertThat(first.questionId()).isEqualTo(2);
        assertThat(first.recommendationSnapshot().path("eligibleArms").get(0).path("score").doubleValue()).isEqualTo(1.5);
        assertThat(numbers(first.contextSnapshot().path("x"))).containsExactly(1., .5, .5, .5, 0., .5, .5);

        var delta = policy.planUpdate(null, issued(first), false);
        assertThat(delta.beforeVersion()).isZero();
        assertThat(delta.afterVersion()).isEqualTo(1);
        assertThat(delta.matrix().get(0).get(0).doubleValue()).isEqualTo(2);
        assertThat(delta.matrix().get(0).get(3).doubleValue()).isEqualTo(.5);
        assertThat(numbers(delta.vector())).containsOnly(0.);
        assertThat(delta.challenge()).isCloseTo(.825, within(1e-12));
        assertThat(delta.reward()).isZero();

        var trained = new Model(1, 1, delta.featureVersion(), delta.policyVersion(), delta.matrix(), delta.vector());
        var history = List.of(new Event(11, 1, NOW, false));
        var second = policy.planIssue(smart(questions.subList(0, 2), history, List.of(new Totals(1, 1, 0)),
                List.of(new Exposure(1, 1, NOW)), Map.of(1L, trained)));
        assertThat(second.questionId()).isEqualTo(5);
        assertThat(second.contextSnapshot().path("qBefore").doubleValue()).isEqualTo(.5);
    }

    @Test
    void rewardUsesIssuedDifficultyAndQWhileUpdateUsesLatestLockedModel() {
        var plan = policy.planIssue(smart(List.of(q(1, 1, "A", "MEDIUM")), List.of(), List.of(), List.of(), Map.of()));
        var once = policy.planUpdate(null, issued(plan), true);
        assertThat(once.reward()).isCloseTo(.9475, within(1e-12));
        var latest = new Model(5, 5, once.featureVersion(), once.policyVersion(), once.matrix(), once.vector());
        var again = policy.planUpdate(latest, issued(plan), false);
        assertThat(again.beforeVersion()).isEqualTo(5);
        assertThat(again.afterVersion()).isEqualTo(6);
        assertThat(again.matrix().get(0).get(0).doubleValue()).isEqualTo(3);
        assertThat(again.vector()).isEqualTo(once.vector());
        assertThat(once.matrix().get(0).get(0).doubleValue()).isEqualTo(2);
    }

    @Test
    void recentWindowsUseSameTimestampAttemptIdAndSeparateChapterFiltering() {
        var samples = new ArrayList<Event>();
        for (int id = 1; id <= 21; id++) {
            boolean inChapter = id <= 6;
            samples.add(new Event(id, inChapter ? 1 : 2, NOW.minusSeconds(259200), id > 1));
        }
        var plan = policy.planIssue(smart(List.of(q(1, 1, "A", "HARD")), samples,
                List.of(new Totals(1, 6, 5), new Totals(2, 15, 15)), List.of(), Map.of()));
        assertThat(numbers(plan.contextSnapshot().path("x"))).containsExactly(1., 22. / 25, 22. / 24,
                7. / 10, 6. / 16, 7. / 9, .5);
        assertThat(plan.recommendationSnapshot().path("targetDifficulty").asText()).isEqualTo("HARD");
    }

    @Test
    void recentRatesHandleOneBelowExactlyAndOneAboveBothWindows() {
        for (var fixture : List.of(
                new WindowCase(19, 1, 20. / 23, 2. / 5),
                new WindowCase(20, 1, 21. / 24, 2. / 5),
                new WindowCase(21, 1, 22. / 24, 2. / 5),
                new WindowCase(4, 4, 5. / 8, 5. / 8),
                new WindowCase(5, 5, 6. / 9, 6. / 9),
                new WindowCase(6, 6, 7. / 10, 7. / 9))) {
            var samples = new ArrayList<Event>();
            for (int id = 1; id <= fixture.globalCount(); id++) {
                samples.add(new Event(id, id <= fixture.chapterCount() ? 1 : 2, NOW, id != 1));
            }
            var plan = policy.planIssue(smart(List.of(q(1, 1, "A", "MEDIUM")), samples,
                    List.of(new Totals(1, fixture.chapterCount(), fixture.chapterCount() - 1),
                            new Totals(2, fixture.globalCount() - fixture.chapterCount(),
                                    fixture.globalCount() - fixture.chapterCount())), List.of(), Map.of()));
            double[] context = LinUcbMath.vector(plan.contextSnapshot().path("x"));
            assertThat(context[2]).isEqualTo(fixture.globalRecent());
            assertThat(context[5]).isEqualTo(fixture.chapterRecent());
        }
    }

    private record WindowCase(int globalCount, int chapterCount, double globalRecent, double chapterRecent) {}

    @Test
    void fallsBackToEasierGradeAndPrioritizesLeastExposedQuestion() {
        var easySeen = new Candidate(3, "AA", 1, "DS01", "SINGLE", "EASY", 1, 1, NOW.minusSeconds(5));
        var chosen = policy.planIssue(smart(List.of(easySeen, q(1, 1, "A", "HARD"), q(2, 1, "B", "EASY")),
                List.of(), List.of(), List.of(), Map.of()));
        assertThat(chosen.questionId()).isEqualTo(2);
        assertThat(chosen.recommendationSnapshot().path("targetDifficulty").asText()).isEqualTo("MEDIUM");
        assertThat(chosen.recommendationSnapshot().path("actualDifficulty").asText()).isEqualTo("EASY");
    }

    @Test
    void nonSmartModesUseSelectedChapterFeaturesAndDoNotRecordSmartScores() {
        var candidates = List.of(q(5, 2, "A", "MEDIUM"));
        for (String mode : List.of("WRONG", "SPECIAL")) {
            var scope = mode.equals("SPECIAL") ? JSON.objectNode().put("chapterCode", "DS02").put("difficulty", "MEDIUM")
                    : JSON.objectNode();
            var plan = policy.planIssue(new IssueInput(9, mode, scope, candidates,
                    List.of(new Event(12, 2, NOW, false)), List.of(new Totals(2, 1, 0)), List.of(), Map.of(), NOW));
            assertThat(plan.recommendationSnapshot().path("eligibleArms")).isEmpty();
            assertThat(plan.recommendationSnapshot().path("targetDifficulty").asText(null))
                    .isEqualTo(mode.equals("SPECIAL") ? "MEDIUM" : null);
            assertThat(plan.contextSnapshot().path("qBefore").doubleValue()).isEqualTo(.4);
            assertThat(policy.planUpdate(null, issued(plan), true).afterVersion()).isEqualTo(1);
        }
    }

    @Test
    void corruptModelAndFutureEventsFailBeforeSelection() {
        var candidates = List.of(q(5, 2, "A", "MEDIUM"));
        assertThatThrownBy(() -> policy.planIssue(smart(candidates, List.of(new Event(2, 2, NOW.plusNanos(1), false)),
                List.of(new Totals(2, 1, 0)), List.of(), Map.of())))
                .isInstanceOf(PracticeRecommendation.NumericalFailure.class);

        var plan = policy.planIssue(smart(candidates, List.of(), List.of(), List.of(), Map.of()));
        var valid = policy.planUpdate(null, issued(plan), true);
        var corrupt = new Model(1, 1, valid.featureVersion(), valid.policyVersion(),
                JSON.arrayNode().add(JSON.arrayNode().add(0)), valid.vector());
        assertThatThrownBy(() -> policy.planIssue(smart(candidates, List.of(), List.of(), List.of(), Map.of(2L, corrupt))))
                .isInstanceOf(PracticeRecommendation.NumericalFailure.class);
        assertThatThrownBy(() -> policy.planUpdate(corrupt, issued(plan), false))
                .isInstanceOf(PracticeRecommendation.NumericalFailure.class);
    }

    @Test
    void issuedVersionCannotAliasV1ThroughIntegerNarrowing() {
        var plan = policy.planIssue(smart(List.of(q(5, 2, "A", "MEDIUM")), List.of(), List.of(), List.of(), Map.of()));
        var altered = (com.fasterxml.jackson.databind.node.ObjectNode) plan.contextSnapshot().deepCopy();
        altered.put("schemaVersion", 4294967297L);
        var invalid = new IssuedContext(altered, "MEDIUM", issued(plan).policyVersion());
        assertThatThrownBy(() -> policy.planUpdate(null, invalid, true))
                .isInstanceOf(PracticeRecommendation.NumericalFailure.class);
    }

    @Test
    void pmaxTieDoesNotIncludeAnArmOnlyCloseToAnotherTiedArm() {
        var questions = List.of(q(1, 1, "A", "MEDIUM"), q(2, 2, "B", "MEDIUM"), q(3, 3, "C", "MEDIUM"));
        var generated = policy.planIssue(smart(questions, List.of(), List.of(), List.of(), Map.of()));
        var training = policy.planUpdate(null, issued(generated), false);
        var preloaded = Map.of(
                2L, model(training, LinUcbMath.identity(), -1e-9),
                3L, model(training, LinUcbMath.identity(), -2e-9));
        var plan = policy.planIssue(smart(questions, List.of(), List.of(),
                List.of(new Exposure(1, 5, NOW), new Exposure(2, 3, NOW)), preloaded));
        assertThat(plan.questionId()).isEqualTo(2);
    }

    @Test
    void anchorToleranceWorksForZeroAndNegativeScoresAndUsesChapterCodeForTies() {
        var questions = List.of(q(3, 3, "C", "MEDIUM"), q(2, 2, "B", "MEDIUM"), q(1, 1, "A", "MEDIUM"));
        var cold = policy.planIssue(smart(questions, List.of(), List.of(), List.of(), Map.of()));
        var training = policy.planUpdate(null, issued(cold), false);
        assertThat(cold.questionId()).isEqualTo(1);
        for (double maximum : new double[]{0., -.5}) {
            var scores = Map.of(
                    1L, model(training, LinUcbMath.identity(), maximum - 1.5),
                    2L, model(training, LinUcbMath.identity(), maximum - 1.5 - 5e-10),
                    3L, model(training, LinUcbMath.identity(), maximum - 1.5 - 2e-9));
            var qualified = policy.planIssue(smart(questions, List.of(), List.of(),
                    List.of(new Exposure(1, 2, NOW), new Exposure(2, 1, NOW)), scores));
            assertThat(qualified.questionId()).isEqualTo(2);
        }
    }

    @Test
    void fallbackUsesNearestDifficultyBeforeExposureAndThenStableQuestionOrder() {
        var history = List.of(new Totals(1, 10, 10));
        var questions = List.of(new Candidate(1, "E", 1, "DS01", "SINGLE", "EASY", 1, 0, null),
                new Candidate(2, "Z", 1, "DS01", "SINGLE", "MEDIUM", 1, 1, NOW.minusSeconds(30)),
                new Candidate(3, "A", 1, "DS01", "SINGLE", "MEDIUM", 1, 1, NOW.minusSeconds(30)),
                new Candidate(4, "B", 1, "DS01", "SINGLE", "MEDIUM", 1, 1, NOW.minusSeconds(1)),
                new Candidate(5, "C", 1, "DS01", "SINGLE", "MEDIUM", 1, 2, NOW.minusSeconds(40)));
        var plan = policy.planIssue(smart(questions, List.of(), history, List.of(), Map.of()));
        var snapshot = plan.recommendationSnapshot();
        assertThat(snapshot.path("targetDifficulty").asText()).isEqualTo("HARD");
        assertThat(snapshot.path("actualDifficulty").asText()).isEqualTo("MEDIUM");
        assertThat(plan.questionId()).isEqualTo(3);
    }

    @Test
    void choleskyRejectsNonPositiveAndApprovedNearSingularBoundary() {
        for (double pivot : new double[]{1e-12, 5e-13, 0, -1}) {
            double[][] a = LinUcbMath.identity();
            a[0][0] = pivot;
            assertThatThrownBy(() -> LinUcbMath.factor(a)).isInstanceOf(PracticeRecommendation.NumericalFailure.class);
        }
        double[][] a = LinUcbMath.identity();
        a[0][0] = 2e-12;
        double[] basis = {1, 0, 0, 0, 0, 0, 0};
        assertThat(LinUcbMath.score(LinUcbMath.factor(a), new double[7], basis))
                .isCloseTo(707106.7811865476, within(1e-7));
    }

    @Test
    void difficultyThresholdsUseSmoothedRateAndColdStartMinAttempts() {
        var questions = List.of(q(1, 1, "A", "EASY"), q(2, 1, "B", "MEDIUM"), q(3, 1, "C", "HARD"));
        var cases = List.of(
                new DifficultyCase(4, 4, .75, 2, "MEDIUM"),
                new DifficultyCase(5, 1, 3. / 9, 1, "EASY"),
                new DifficultyCase(996, 397, .399, 1, "EASY"),
                new DifficultyCase(996, 398, .400, 2, "MEDIUM"),
                new DifficultyCase(996, 697, .699, 2, "MEDIUM"),
                new DifficultyCase(996, 698, .700, 3, "HARD"));
        for (var fixture : cases) {
            var plan = policy.planIssue(smart(questions, List.of(), List.of(
                    new Totals(1, fixture.attempts(), fixture.correct())), List.of(), Map.of()));
            assertThat(plan.contextSnapshot().path("qBefore").doubleValue()).isEqualTo(fixture.rate());
            assertThat(plan.questionId()).isEqualTo(fixture.questionId());
            assertThat(plan.recommendationSnapshot().path("targetDifficulty").asText()).isEqualTo(fixture.target());
        }
    }

    private record DifficultyCase(long attempts, long correct, double rate, long questionId, String target) {}

    @Test
    void featureAndRewardBoundariesFollowTheV1Snapshot() {
        var questions = List.of(q(1, 1, "A", "MEDIUM"));
        var exactlyNow = policy.planIssue(smart(questions, List.of(new Event(1, 1, NOW, true)),
                List.of(new Totals(1, 10, 3)), List.of(), Map.of()));
        assertThat(numbers(exactlyNow.contextSnapshot().path("x"))).containsExactly(
                1., 5. / 14, 3. / 5, 5. / 14, .5, 3. / 5, 0.);
        var cold = policy.planIssue(smart(questions, List.of(), List.of(), List.of(), Map.of()));
        var context = issued(cold);
        for (var entry : Map.of("EASY", .575, "MEDIUM", .825, "HARD", .75).entrySet()) {
            var delta = policy.planUpdate(null,
                    new IssuedContext(context.contextSnapshot(), entry.getKey(), context.policyVersion()), true);
            close(delta.challenge(), entry.getValue());
            close(delta.reward(), .70 + .30 * entry.getValue());
        }
        assertThatThrownBy(() -> policy.planIssue(smart(List.of(q(1, 1, "A", "UNKNOWN")),
                List.of(), List.of(), List.of(), Map.of()))).isInstanceOf(PracticeRecommendation.NumericalFailure.class);
        assertThatThrownBy(() -> policy.planIssue(smart(questions, List.of(), List.of(new Totals(1, -1, 0)),
                List.of(), Map.of()))).isInstanceOf(PracticeRecommendation.NumericalFailure.class);
    }

    @Test
    void unitBasisRankOneUpdatesRoundTripAndKeepOtherArmIndependent() throws Exception {
        var plan = policy.planIssue(smart(List.of(q(1, 1, "A", "MEDIUM"), q(2, 2, "B", "MEDIUM")),
                List.of(), List.of(), List.of(), Map.of()));
        var context = (com.fasterxml.jackson.databind.node.ObjectNode) plan.contextSnapshot().deepCopy();
        double[] basis = {1, 0, 0, 0, 0, 0, 0};
        context.set("x", LinUcbMath.array(basis));
        context.put("qBefore", 0.);
        var issued = new IssuedContext(context, "MEDIUM", "linucb-v1");
        var identity = LinUcbMath.factor(LinUcbMath.identity());
        close(LinUcbMath.score(identity, new double[7], basis), 1.);
        close(LinUcbMath.score(identity, new double[7], new double[]{1, 1, 0, 0, 0, 0, 0}), Math.sqrt(2.));
        var first = policy.planUpdate(null, issued, true);
        var mapper = new ObjectMapper();
        var stored = new Model(1, 1, first.featureVersion(), first.policyVersion(),
                mapper.readTree(mapper.writeValueAsString(first.matrix())),
                mapper.readTree(mapper.writeValueAsString(first.vector())));
        close(LinUcbMath.score(LinUcbMath.factor(LinUcbMath.matrix(stored.matrix())),
                LinUcbMath.vector(stored.vector()), basis), first.reward() / 2. + Math.sqrt(.5));
        var second = policy.planUpdate(stored, issued, false);
        assertThat(second.afterVersion()).isEqualTo(2);
        assertThat(second.matrix().get(0).get(0).doubleValue()).isEqualTo(3.);
        assertThat(stored.matrix().get(0).get(0).doubleValue()).isEqualTo(2.);
        assertThat(second.vector()).isEqualTo(stored.vector());
        close(LinUcbMath.score(LinUcbMath.factor(LinUcbMath.matrix(second.matrix())),
                LinUcbMath.vector(second.vector()), basis), first.reward() / 3. + Math.sqrt(1. / 3));

        var otherArm = policy.planIssue(smart(List.of(q(2, 2, "B", "MEDIUM")), List.of(), List.of(),
                List.of(), Map.of(1L, stored)));
        assertThat(otherArm.recommendationSnapshot().path("modelVersion").longValue()).isZero();
        close(otherArm.recommendationSnapshot().path("eligibleArms").get(0).path("score").doubleValue(), 1.5);
    }

    @Test
    void numericalQuadraticBoundaryFailsClosedOutsideTolerance() {
        var solver = org.mockito.Mockito.mock(org.apache.commons.math3.linear.DecompositionSolver.class);
        var x = new org.apache.commons.math3.linear.ArrayRealVector(new double[]{1, 0, 0, 0, 0, 0, 0});
        var b = new org.apache.commons.math3.linear.ArrayRealVector(7);
        org.mockito.Mockito.when(solver.solve(b)).thenReturn(b);
        for (double value : new double[]{-5e-13, -1e-12}) {
            org.mockito.Mockito.when(solver.solve(x))
                    .thenReturn(new org.apache.commons.math3.linear.ArrayRealVector(new double[]{value, 0, 0, 0, 0, 0, 0}));
            assertThat(LinUcbMath.score(solver, b.toArray(), x.toArray())).isZero();
        }
        for (double value : new double[]{-2e-12, Double.NaN, Double.POSITIVE_INFINITY}) {
            org.mockito.Mockito.when(solver.solve(x))
                    .thenReturn(new org.apache.commons.math3.linear.ArrayRealVector(new double[]{value, 0, 0, 0, 0, 0, 0}));
            assertThatThrownBy(() -> LinUcbMath.score(solver, b.toArray(), x.toArray()))
                    .isInstanceOf(PracticeRecommendation.NumericalFailure.class);
        }
    }

    @Test
    void productionScoreMatchesPythonMeanAndExploration() throws Exception {
        JsonNode fixture;
        try (var input = getClass().getResourceAsStream("/recommendation/g4-scoring-golden.json")) {
            fixture = new ObjectMapper().readTree(input);
        }
        var cases = fixture.required("fixtures");
        assertThat(cases).hasSize(6);
        for (JsonNode sample : cases) {
            var solver = LinUcbMath.factor(LinUcbMath.matrix(sample.required("a")));
            var features = LinUcbMath.vector(sample.required("x"));
            var b = LinUcbMath.vector(sample.required("b"));
            // With b=0 the exploitation term vanishes, leaving the production exploration term.
            double bonus = LinUcbMath.score(solver, new double[features.length], features);
            double score = LinUcbMath.score(solver, b, features);
            close(bonus, sample.required("bonus").doubleValue());
            close(score - bonus, sample.required("mean").doubleValue());
            close(score, sample.required("score").doubleValue());
        }
    }

    @Test
    void productionMatchesIndependentPythonGoldenForTwoQuestions() throws Exception {
        JsonNode fixture;
        try (var input = getClass().getResourceAsStream("/recommendation/m1-golden.json")) {
            fixture = new ObjectMapper().readTree(input);
        }
        var questions = List.of(q(1, 1, "GOLDEN01", "MEDIUM"), q(2, 1, "GOLDEN02", "MEDIUM"),
                q(3, 2, "GOLDEN03", "MEDIUM"));
        var first = policy.planIssue(smart(questions, List.of(), List.of(), List.of(), Map.of()));
        var afterWrong = policy.planUpdate(null, issued(first), false);
        assertGolden(first, afterWrong, fixture.get("first"));
        var model = new Model(1, 1, afterWrong.featureVersion(), afterWrong.policyVersion(), afterWrong.matrix(),
                afterWrong.vector());
        var second = policy.planIssue(smart(questions.subList(1, 3), List.of(new Event(1, 1, NOW, false)),
                List.of(new Totals(1, 1, 0)), List.of(new Exposure(1, 1, NOW)), Map.of(1L, model)));
        assertGolden(second, policy.planUpdate(null, issued(second), true), fixture.get("second"));
        close(second.recommendationSnapshot().path("eligibleArms").get(0).path("score").doubleValue(),
                fixture.path("second").path("otherScore").doubleValue());
    }

    private static Model model(PracticeRecommendation.ModelDelta generated, double[][] a, double meanComponent) {
        var array = JSON.arrayNode();
        for (var row : a) array.add(LinUcbMath.array(row));
        return new Model(1, 1, generated.featureVersion(), generated.policyVersion(), array,
                LinUcbMath.array(new double[]{meanComponent, 0, 0, 0, 0, 0, 0}));
    }

    private static void assertGolden(PracticeRecommendation.IssuePlan plan, PracticeRecommendation.ModelDelta delta,
                                     JsonNode expected) {
        var recommendation = plan.recommendationSnapshot();
        String chapter = recommendation.path("chosenChapter").asText();
        assertThat(chapter).isEqualTo(expected.path("chapter").asText());
        assertThat(recommendation.path("questionOrderEvidence").path("questionCode").asText())
                .isEqualTo(expected.path("code").asText());
        assertThat(recommendation.path("targetDifficulty").asText()).isEqualTo(expected.path("target").asText());
        assertThat(recommendation.path("actualDifficulty").asText()).isEqualTo(expected.path("actual").asText());
        var chosenArms = new ArrayList<JsonNode>();
        for (JsonNode arm : recommendation.path("eligibleArms")) {
            if (chapter.equals(arm.path("chapterCode").asText())) chosenArms.add(arm);
        }
        assertThat(chosenArms).hasSize(1);
        var score = chosenArms.get(0).required("score");
        assertThat(score.isNumber()).isTrue();
        close(score.doubleValue(), expected.path("score").doubleValue());
        compare(plan.contextSnapshot().path("x"), expected.path("features"));
        compare(delta.matrix(), expected.path("a"));
        compare(delta.vector(), expected.path("b"));
        close(delta.challenge(), expected.path("challenge").doubleValue());
        close(delta.reward(), expected.path("reward").doubleValue());
    }

    private static void compare(JsonNode actual, JsonNode wanted) {
        if (wanted.isArray()) {
            assertThat(actual.isArray()).isTrue();
            assertThat(actual.size()).isEqualTo(wanted.size());
            for (int i = 0; i < wanted.size(); i++) compare(actual.get(i), wanted.get(i));
        } else {
            assertThat(actual.isNumber()).isTrue();
            close(actual.doubleValue(), wanted.doubleValue());
        }
    }

    private static void close(double actual, double wanted) {
        assertThat(actual).isCloseTo(wanted,
                within(1e-10 + 1e-9 * Math.max(Math.abs(actual), Math.abs(wanted))));
    }

    private static Candidate q(long id, long arm, String code, String difficulty) {
        return new Candidate(id, code, arm, "DS0" + arm, "SINGLE", difficulty, 1, 0, null);
    }

    private static IssueInput smart(List<Candidate> questions, List<Event> events, List<Totals> totals,
                                    List<Exposure> exposures, Map<Long, Model> models) {
        return new IssueInput(9, "SMART", JSON.objectNode(), questions, events, totals, exposures, models, NOW);
    }

    private static IssuedContext issued(PracticeRecommendation.IssuePlan plan) {
        var rec = plan.recommendationSnapshot();
        return new IssuedContext(plan.contextSnapshot(), rec.path("actualDifficulty").asText(), rec.path("policyVersion").asText());
    }

    private static List<Double> numbers(JsonNode array) {
        var result = new ArrayList<Double>();
        array.forEach(node -> result.add(node.doubleValue()));
        return result;
    }
}
