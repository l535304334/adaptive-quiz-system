package app.quiz.practice;

import app.quiz.recommendation.PracticeRecommendation;
import app.quiz.recommendation.PracticeRecommendation.Candidate;
import app.quiz.recommendation.PracticeRecommendation.Exposure;
import app.quiz.recommendation.PracticeRecommendation.IssueInput;
import app.quiz.recommendation.PracticeRecommendation.IssuedContext;
import app.quiz.recommendation.PracticeRecommendation.Model;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class G3RecommendationTest {
    @Test
    void g3AssemblyChoosesOnlyItsPrimaryFixtureWhenProductionBeanIsPresent() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.scan("app.quiz.recommendation");
            context.registerBean(G3Database.class, () -> mock(G3Database.class));
            context.registerBean(G3JdbcTrace.class, G3JdbcTrace::new);
            context.register(G3MySqlIT.Configuration.class);
            context.refresh();
            assertEquals(2, context.getBeansOfType(PracticeRecommendation.class).size());
            assertInstanceOf(G3Recommendation.class, context.getBeanProvider(PracticeRecommendation.class).getIfAvailable());
        }
    }

    @Test
    void selectsFirstCandidateAndRecordsModelAndExposureForEverySmartChapter() {
        var testPolicy = new G3Recommendation();
        var now = Instant.parse("2026-11-14T08:00:00Z");
        var previous = now.minusSeconds(1);
        var first = new Candidate(7, "g3_r01_ds02_m", 2, "DS02", "MULTIPLE", "MEDIUM", 1, 3, previous);
        var second = new Candidate(4, "g3_r01_ds01_e", 1, "DS01", "SINGLE", "EASY", 1, 0, null);
        var input = new IssueInput(1, "SMART", JsonNodeFactory.instance.objectNode(), List.of(first, second),
                List.of(), List.of(), List.of(new Exposure(2, 5, previous)), Map.of(2L,
                new Model(2, 2, "ignored", "ignored", null, null)), now);

        var plan = testPolicy.planIssue(input);
        assertEquals(first.id(), plan.questionId());
        assertEquals(now.toString(), plan.contextSnapshot().path("asOf").asText());
        var details = plan.recommendationSnapshot();
        assertEquals(first.difficulty(), details.path("targetDifficulty").asText());
        assertEquals(first.code(), details.path("questionOrderEvidence").path("questionCode").asText());
        assertEquals(previous.toString(), details.path("questionOrderEvidence").path("lastIssuedAt").asText());
        assertEquals(2, details.path("eligibleArms").size());
        var arm = details.path("eligibleArms").get(0);
        assertEquals(first.chapterCode(), arm.path("chapterCode").asText());
        assertEquals(2, arm.path("modelVersion").asLong());
        assertEquals(5, arm.path("smartIssueCount").asLong());
        assertEquals(plan.contextSnapshot().path("x"), arm.path("x"));
    }

    @Test
    void advancesModelOnWrongAndCorrectAnswerWithBoundedDeterministicReward() {
        var testPolicy = new G3Recommendation();
        var now = Instant.parse("2026-11-14T08:00:00Z");
        var withinWrong = new Candidate(4, "g3_r01_ds01_e", 1, "DS01", "SINGLE", "EASY", 1, 0, null);
        var input = new IssueInput(1, "WRONG", JsonNodeFactory.instance.objectNode(), List.of(withinWrong),
                List.of(), List.of(), List.of(), Map.of(), now);
        var plan = testPolicy.planIssue(input);
        assertTrue(plan.recommendationSnapshot().path("targetDifficulty").isNull());
        assertTrue(plan.recommendationSnapshot().path("eligibleArms").isEmpty());
        var issued = new IssuedContext(plan.contextSnapshot(), withinWrong.difficulty(),
                plan.recommendationSnapshot().path("policyVersion").asText());

        var wrong = testPolicy.planUpdate(null, issued, false);
        var state = new Model(wrong.afterVersion(), 1, wrong.featureVersion(), wrong.policyVersion(),
                wrong.matrix(), wrong.vector());
        var right = testPolicy.planUpdate(state, issued, true);
        assertEquals(0, wrong.beforeVersion());
        assertEquals(1, wrong.afterVersion());
        assertEquals(0.0, wrong.reward());
        assertEquals(wrong.afterVersion(), right.beforeVersion());
        assertEquals(2, right.afterVersion());
        assertEquals(.5, right.reward());
        assertEquals(7, right.vector().size());
        assertEquals(7, right.matrix().size());
        assertEquals(7, right.matrix().get(0).size());
        assertEquals(3.0, right.matrix().get(0).get(0).asDouble());
        assertEquals(.5, right.vector().get(0).asDouble());
    }
}
