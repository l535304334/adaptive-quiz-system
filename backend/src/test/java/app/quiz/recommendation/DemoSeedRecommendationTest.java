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
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class DemoSeedRecommendationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant FIRST_ISSUE = Instant.parse("2026-11-29T05:00:00Z");

    @Test
    void productionPolicyUsesTheExactDemoSeedMetadataAndMovesToTheOtherChapterAfterThePlannedWrongAnswer()
            throws Exception {
        Path base = Path.of(System.getProperty("basedir", ".")).toAbsolutePath().normalize();
        Path project = base.endsWith("backend") ? base.getParent() : base;
        Path seedPath = project.resolve("db/seeds/demo-v1.json");
        JsonNode seed = JSON.readTree(seedPath.toFile());
        assertThat(seed.path("kind").asText()).isEqualTo("demo");
        assertThat(seed.path("questions").size()).isEqualTo(4);
        var candidates = new ArrayList<Candidate>();
        var questions = new HashMap<Long, JsonNode>();
        for (JsonNode question : seed.path("questions")) {
            String chapter = question.path("chapterCode").asText();
            long chapterId = switch (chapter) {
                case "DS01" -> 1L;
                case "DS02" -> 2L;
                default -> throw new AssertionError("Unexpected demonstration chapter: " + chapter);
            };
            long fixtureId = candidates.size() + 1L;
            candidates.add(new Candidate(fixtureId, question.path("code").asText(), chapterId, chapter,
                    question.path("type").asText(), question.path("difficulty").asText(),
                    question.path("revision").intValue(), 0L, null));
            questions.put(fixtureId, question);
        }

        var policy = new LinUcbRecommendation();
        var first = policy.planIssue(new IssueInput(1, "SMART", JSON.createObjectNode(), candidates,
                List.of(), List.of(), List.of(), Map.of(), FIRST_ISSUE));
        assertThat(first.recommendationSnapshot().path("policyVersion").asText()).isEqualTo("linucb-v1");
        assertThat(first.recommendationSnapshot().path("chosenChapter").asText()).isEqualTo("DS01");
        assertThat(first.recommendationSnapshot().path("modelVersion").longValue()).isZero();
        JsonNode firstQuestion = questions.get(first.questionId());
        assertThat(firstQuestion.path("code").asText()).isEqualTo("DEMO_DS01_01");
        assertThat(firstQuestion.path("answer").get(0).asText()).isEqualTo("B");
        assertThat(firstQuestion.path("options").get(0).path("key").asText()).isEqualTo("A");

        var firstUpdate = policy.planUpdate(null, issued(first), false);
        assertThat(firstUpdate.beforeVersion()).isZero();
        assertThat(firstUpdate.afterVersion()).isEqualTo(1);
        assertThat(firstUpdate.reward()).isZero();
        assertThat(firstUpdate.matrix().get(0).get(0).doubleValue()).isEqualTo(2.);
        assertThat(firstUpdate.vector()).allSatisfy(value -> assertThat(value.doubleValue()).isZero());
        Model updated = new Model(1L, 1L, firstUpdate.featureVersion(), firstUpdate.policyVersion(),
                firstUpdate.matrix(), firstUpdate.vector());

        Instant firstSubmission = FIRST_ISSUE.plusSeconds(1);
        Instant secondIssue = firstSubmission.plusSeconds(1);
        var next = policy.planIssue(new IssueInput(1, "SMART", JSON.createObjectNode(),
                candidates.stream().filter(question -> question.id() != first.questionId()).toList(),
                List.of(new Event(1, 1, firstSubmission, false)), List.of(new Totals(1, 1, 0)),
                List.of(new Exposure(1, 1, FIRST_ISSUE)), Map.of(1L, updated), secondIssue));
        assertThat(next.questionId()).isNotEqualTo(first.questionId());
        assertThat(next.recommendationSnapshot().path("chosenChapter").asText()).isEqualTo("DS02");
        assertThat(next.recommendationSnapshot().path("modelVersion").longValue()).isZero();
        JsonNode secondQuestion = questions.get(next.questionId());
        assertThat(secondQuestion.path("code").asText()).isEqualTo("DEMO_DS02_01");
        assertThat(secondQuestion.path("answer").isBoolean()).isTrue();
        assertThat(secondQuestion.path("answer").asBoolean()).isFalse();
        var secondUpdate = policy.planUpdate(null, issued(next), true);
        assertThat(secondUpdate.afterVersion()).isEqualTo(1);
        assertThat(secondUpdate.reward()).isCloseTo(.9475, within(1e-12));
    }

    private static IssuedContext issued(PracticeRecommendation.IssuePlan plan) {
        JsonNode recommendation = plan.recommendationSnapshot();
        return new IssuedContext(plan.contextSnapshot(), recommendation.path("actualDifficulty").asText(),
                recommendation.path("policyVersion").asText());
    }
}
