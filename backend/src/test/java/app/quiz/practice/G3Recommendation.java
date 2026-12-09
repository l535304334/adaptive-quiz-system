package app.quiz.practice;

import app.quiz.recommendation.PracticeRecommendation;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.util.HashSet;

/** Fixed test policy for the G3 persistence contract. */
final class G3Recommendation implements PracticeRecommendation {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final String FEATURE_VERSION = "g3-feature-1";
    private static final String POLICY_VERSION = "g3-policy-1";
    private static final String REWARD_VERSION = "g3-reward-1";
    private static final int DIMENSIONS = 7;

    @Override
    public IssuePlan planIssue(IssueInput input) {
        Candidate chosen = input.candidates().get(0);
        long modelVersion = version(input.models().get(chosen.chapterId()));
        var context = JSON.objectNode().put("schemaVersion", 1).put("featureVersion", FEATURE_VERSION)
                .put("asOf", input.issuedAt().toString()).put("qBefore", .5);
        context.set("x", features());
        context.putObject("parameters").put("recent_global_window", 20).put("recent_arm_window", 5)
                .put("prior_mu", .5).put("prior_kappa", 4).put("count_scale", 10)
                .put("elapsed_days_scale", 3).put("unseen_arm_elapsed_feature", .5);

        var details = JSON.objectNode().put("schemaVersion", 1).put("policyVersion", POLICY_VERSION)
                .put("mode", input.mode()).put("chosenChapter", chosen.chapterCode())
                .put("actualDifficulty", chosen.difficulty()).put("modelVersion", modelVersion);
        var evidence = details.putObject("questionOrderEvidence").put("questionCode", chosen.code())
                .put("actualDifficulty", chosen.difficulty()).put("issuedCount", chosen.issuedCount());
        evidence.put("lastIssuedAt", chosen.lastIssuedAt() == null ? null : chosen.lastIssuedAt().toString());
        var arms = details.putArray("eligibleArms");
        switch (input.mode()) {
            case "SMART" -> {
                details.put("targetDifficulty", chosen.difficulty());
                var seen = new HashSet<Long>();
                for (Candidate candidate : input.candidates()) {
                    long chapter = candidate.chapterId();
                    if (seen.add(chapter)) {
                        long exposure = input.smartExposure().stream().filter(value -> value.chapterId() == chapter)
                                .mapToLong(Exposure::count).findFirst().orElse(0);
                        arms.addObject().put("chapterCode", candidate.chapterCode())
                                .put("score", chapter == chosen.chapterId() ? 1.0 : 0.0)
                                .put("modelVersion", version(input.models().get(chapter)))
                                .put("smartIssueCount", exposure).set("x", features());
                    }
                }
            }
            case "SPECIAL" -> details.put("targetDifficulty", input.scope().path("difficulty").textValue());
            case "WRONG" -> details.putNull("targetDifficulty");
            default -> throw new IllegalArgumentException("Unsupported G3 fixture mode");
        }
        return new IssuePlan(chosen.id(), chosen.revision(), context, details);
    }

    @Override
    public ModelDelta planUpdate(Model current, IssuedContext issued, boolean correct) {
        long before = version(current);
        long after = Math.incrementExact(before);
        double challenge = .5;
        double reward = correct ? challenge : 0;
        double priorReward = current == null ? 0 : current.vector().get(0).doubleValue();
        var matrix = JSON.arrayNode();
        var vector = JSON.arrayNode();
        for (int i = 0; i < DIMENSIONS; i++) {
            var row = matrix.addArray();
            for (int j = 0; j < DIMENSIONS; j++) {
                row.add(i == j ? (i == 0 ? 1.0 + after : 1.0) : 0.0);
            }
            vector.add(i == 0 ? priorReward + reward : 0.0);
        }
        return new ModelDelta(before, after, FEATURE_VERSION, POLICY_VERSION, matrix, vector,
                challenge, reward, REWARD_VERSION);
    }

    private static long version(Model model) {
        return model == null ? 0 : model.version();
    }

    private static ArrayNode features() {
        return JSON.arrayNode().add(1).add(.5).add(.5).add(.5).add(0).add(.5).add(.5);
    }
}
