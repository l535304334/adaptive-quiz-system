package app.quiz.practice;

import java.util.List;

public final class PracticeViews {
    private PracticeViews() {}

    public record Option(String key, String text) {}
    public record Question(String questionId, int revision, String type, String stem, List<Option> options,
                           String chapterCode, String difficulty) {}
    record Item(String itemId, String sessionId, int sequenceNo, String status, String issuedAt, Question question) {}
    public record Progress(String sessionId, String status, int targetCount, int completedCount) {}
    public record Feedback(String itemId, String attemptId, List<String> selectedKeys, boolean isCorrect,
                           List<String> correctKeys, String explanation, String submittedAt, Progress progress) {}
    record Session(String sessionId, String mode, String status, long version, int targetCount, int completedCount,
                   String startedAt, String endedAt, Item pendingItem, Feedback lastFeedback) {}
    record Issued(String kind, Item item) {}
    record Exhausted(String kind, Session session) {}
}
