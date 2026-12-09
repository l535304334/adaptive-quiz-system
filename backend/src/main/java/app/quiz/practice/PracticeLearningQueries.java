package app.quiz.practice;

import app.quiz.auth.Actor;
import app.quiz.records.LearningQueries;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.sql.SQLException;
import java.util.List;

@Service
@ConditionalOnProperty(name = "QUIZ_PRACTICE_DB_ENABLED", havingValue = "true")
class PracticeLearningQueries implements LearningQueries {
    private final PracticeTransactions transactions;
    private final ObjectMapper mapper;

    PracticeLearningQueries(PracticeTransactions transactions, ObjectMapper mapper) {
        this.transactions = transactions;
        this.mapper = mapper;
    }

    @Override
    public Page<HistoryEntry> history(Actor actor, Long session, int page, int pageSize, long deadline) {
        long offset = offset(page, pageSize);
        return read(actor, deadline, store -> {
            if (session != null && store.session(actor.id(), session, false) == null) {
                throw PracticeFailure.missing();
            }
            var result = store.history(actor.id(), session, pageSize, offset);
            var items = result.items().stream().map(row -> new HistoryEntry(id(row.item()), id(row.session()),
                    row.mode(), row.status(), row.issued().toString(), question(row), feedback(row))).toList();
            return new Page<>(items, page, pageSize, result.total());
        });
    }

    @Override
    public Page<MistakeView> mistakes(Actor actor, int page, int pageSize, long deadline) {
        long offset = offset(page, pageSize);
        return read(actor, deadline, store -> {
            var result = store.mistakes(actor.id(), pageSize, offset);
            var items = result.items().stream().map(row -> {
                var feedback = feedback(row);
                if (feedback == null || feedback.isCorrect()) {
                    throw PracticeFailure.internal();
                }
                return new MistakeView(id(row.item()), question(row), feedback);
            }).toList();
            return new Page<>(items, page, pageSize, result.total());
        });
    }

    @Override
    public List<ChapterStats> chapterStats(Actor actor, long deadline) {
        return read(actor, deadline, store -> store.chapterCounts(actor.id()).stream()
                .map(row -> new ChapterStats(id(row.chapter()), row.attempts(), row.correct(), row.issued(),
                        row.smartIssued(), row.skipped(), row.attempts() == 0 ? null : (double) row.correct() / row.attempts()))
                .toList());
    }

    private <T> T read(Actor actor, long deadline, Query<T> query) {
        PracticeService.requireLearner(actor);
        return transactions.run(deadline, true, (connection, budget) -> {
            var store = new PracticeStore(connection, budget, mapper);
            PracticeService.verifyAccount(store.account(actor.id(), false));
            return query.read(store);
        });
    }

    private PracticeViews.Question question(PracticeStore.RecordedItem row) {
        return PracticeService.questionView(row.question(), row.revision(), row.visible());
    }

    private PracticeViews.Feedback feedback(PracticeStore.RecordedItem row) {
        if (!"ANSWERED".equals(row.status())) {
            return null;
        }
        var record = row.feedback();
        if (record == null || record.body() == null || !record.body().path("isCorrect").isBoolean()) {
            throw PracticeFailure.internal();
        }
        var feedback = PracticeService.recordedFeedback(mapper, record, row.session());
        if (feedback.isCorrect() != row.correct()) {
            throw PracticeFailure.internal();
        }
        return feedback;
    }

    private static long offset(int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw PracticeFailure.invalid();
        }
        return (page - 1L) * pageSize;
    }

    private static String id(long id) {
        return Long.toString(id);
    }

    @FunctionalInterface
    private interface Query<T> {
        T read(PracticeStore store) throws SQLException;
    }
}
