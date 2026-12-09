package app.quiz.records;

import app.quiz.auth.Actor;
import app.quiz.practice.PracticeViews.Feedback;
import app.quiz.practice.PracticeViews.Question;

import java.util.List;

public interface LearningQueries {
    Page<HistoryEntry> history(Actor actor, Long session, int page, int pageSize, long deadline);
    Page<MistakeView> mistakes(Actor actor, int page, int pageSize, long deadline);
    List<ChapterStats> chapterStats(Actor actor, long deadline);

    record Page<T>(List<T> items, int page, int pageSize, long total) {}
    record HistoryEntry(String itemId, String sessionId, String mode, String itemStatus, String issuedAt,
                        Question question, Feedback feedback) {}
    record MistakeView(String itemId, Question question, Feedback feedback) {}
    record ChapterStats(String chapterId, long effectiveAttempts, long correctAttempts, long issuedCount,
                        long smartIssuedCount, long skippedCount, Double rawAccuracy) {}
}
