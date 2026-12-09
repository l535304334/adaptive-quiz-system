package app.quiz.recommendation;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Pure recommendation and update boundary. The caller owns all database operations. */
public interface PracticeRecommendation {
    IssuePlan planIssue(IssueInput input);
    ModelDelta planUpdate(Model current, IssuedContext issued, boolean correct);

    final class NumericalFailure extends RuntimeException {
        public NumericalFailure(String reason) {
            super(reason);
        }

        public NumericalFailure(String reason, Throwable cause) {
            super(reason, cause);
        }
    }

    record Candidate(long id, String code, long chapterId, String chapterCode, String type, String difficulty,
                     int revision, long issuedCount, Instant lastIssuedAt) {}
    record Event(long id, long chapterId, Instant submittedAt, boolean correct) {}
    record Totals(long chapterId, long attempts, long correct) {}
    record Exposure(long chapterId, long count, Instant lastIssuedAt) {}
    record Model(long version, long effectiveUpdates, String featureVersion, String policyVersion,
                 JsonNode matrix, JsonNode vector) {}
    record IssueInput(long userId, String mode, JsonNode scope, List<Candidate> candidates, List<Event> attempts, List<Totals> totals,
                      List<Exposure> smartExposure, Map<Long, Model> models, Instant issuedAt) {}
    record IssuePlan(long questionId, int revision, JsonNode contextSnapshot, JsonNode recommendationSnapshot) {}
    record IssuedContext(JsonNode contextSnapshot, String actualDifficulty, String policyVersion) {}
    record ModelDelta(long beforeVersion, long afterVersion, String featureVersion, String policyVersion,
                      JsonNode matrix, JsonNode vector, double challenge, double reward, String rewardVersion) {}
}
