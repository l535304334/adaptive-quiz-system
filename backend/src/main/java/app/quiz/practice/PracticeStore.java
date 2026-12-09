package app.quiz.practice;

import app.quiz.recommendation.PracticeRecommendation.Candidate;
import app.quiz.recommendation.PracticeRecommendation.Event;
import app.quiz.recommendation.PracticeRecommendation.Exposure;
import app.quiz.recommendation.PracticeRecommendation.Model;
import app.quiz.recommendation.PracticeRecommendation.ModelDelta;
import app.quiz.recommendation.PracticeRecommendation.Totals;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

final class PracticeStore {
    private static final String RECORD_COLUMNS = """
            i.id AS item_id,i.session_id,s.mode,i.status,i.issued_at,i.question_id,i.question_revision,
            i.public_snapshot,a.id AS attempt_id,a.is_correct,c.response_body_json
            """;
    private static final String OWNED_ITEMS = """
            FROM practice_sessions s JOIN session_items i ON i.session_id=s.id
            WHERE s.user_id=?
            """;
    private static final String FEEDBACK_JOIN = """
            LEFT JOIN command_idempotency c
              ON c.user_id=s.user_id AND c.command_type='SUBMIT' AND c.resource_id=i.id AND a.id IS NOT NULL
            """;
    private static final String ACTIVE_MISTAKES = """
            WITH ranked_attempts AS (
                SELECT a.id,a.is_correct,a.submitted_at,a.item_id,
                       ROW_NUMBER() OVER (PARTITION BY i.question_id ORDER BY a.submitted_at DESC,a.id DESC) AS attempt_rank
                FROM practice_sessions s JOIN session_items i ON i.session_id=s.id
                JOIN answer_attempts a ON a.item_id=i.id
                WHERE s.user_id=? AND i.status='ANSWERED'
            ), active_mistakes AS (
                SELECT id,is_correct,submitted_at,item_id FROM ranked_attempts WHERE attempt_rank=1 AND is_correct=0
            )
            """;

    private final Connection connection;
    private final PracticeTransactions.Budget budget;
    private final ObjectMapper mapper;

    PracticeStore(Connection connection, PracticeTransactions.Budget budget, ObjectMapper mapper) {
        this.connection = connection;
        this.budget = budget;
        this.mapper = mapper;
    }

    Account account(long user, boolean lock) throws SQLException {
        return one("SELECT role,status FROM users WHERE id=?" + (lock ? " FOR UPDATE" : ""),
                rs -> new Account(rs.getString(1), rs.getString(2)), user);
    }

    Session session(long user, long id, boolean lock) throws SQLException {
        return one("SELECT * FROM practice_sessions WHERE user_id=? AND id=?" + (lock ? " FOR UPDATE" : ""),
                this::session, user, id);
    }

    Session active(long user, boolean lock) throws SQLException {
        return one("SELECT * FROM practice_sessions WHERE active_user_id=?" + (lock ? " FOR UPDATE" : ""),
                this::session, user);
    }

    private Session session(ResultSet rs) throws SQLException {
        return new Session(rs.getLong("id"), rs.getString("mode"), json(rs.getString("scope_json")), rs.getString("status"),
                rs.getInt("target_count"), rs.getInt("completed_count"), rs.getLong("version"),
                instant(rs, "started_at"), instant(rs, "ended_at"));
    }

    Item item(long sid, long id, boolean lock) throws SQLException {
        return one("SELECT * FROM session_items WHERE session_id=? AND id=?" + (lock ? " FOR UPDATE" : ""),
                this::item, sid, id);
    }

    Item pending(long sid, boolean lock) throws SQLException {
        return one("SELECT * FROM session_items WHERE issued_session_id=?" + (lock ? " FOR UPDATE" : ""), this::item, sid);
    }

    private Item item(ResultSet rs) throws SQLException {
        return new Item(rs.getLong("id"), rs.getLong("session_id"), rs.getLong("question_id"),
                rs.getLong("knowledge_point_id"), rs.getInt("question_revision"), rs.getInt("sequence_no"),
                rs.getString("status"), instant(rs, "issued_at"), json(rs.getString("public_snapshot")),
                json(rs.getString("grading_snapshot")), json(rs.getString("context_snapshot")),
                json(rs.getString("recommendation_snapshot")));
    }

    Saved saved(long user, PracticeCommand command) throws SQLException {
        return one("""
                SELECT request_fingerprint,fingerprint_version,http_status,response_body_json,resource_id
                FROM command_idempotency WHERE user_id=? AND command_type=? AND idempotency_key=?
                """, rs -> new Saved(rs.getBytes(1), rs.getString(2), rs.getInt(3), json(rs.getString(4)), rs.getLong(5)),
                user, command.type().name(), command.key());
    }

    void save(long user, PracticeCommand command, byte[] fingerprint, PracticeService.Result result, Instant now) throws SQLException {
        update("""
                INSERT INTO command_idempotency (user_id,command_type,idempotency_key,request_fingerprint,
                    fingerprint_version,http_status,response_body_json,resource_id,completed_at)
                VALUES (?,?,?,?,'1',?,?,?,?)
                """, user, command.type().name(), command.key(), fingerprint, result.status(),
                mapper.valueToTree(result.data()).toString(), result.resource(), utc(now));
    }

    List<Candidate> candidates(long user, long sid, String mode, JsonNode scope) throws SQLException {
        String sql = """
                SELECT q.id,q.code,q.knowledge_point_id,k.code AS chapter_code,q.question_type,q.difficulty,q.revision,
                  (SELECT COUNT(*) FROM session_items i JOIN practice_sessions s ON s.id=i.session_id
                    WHERE i.question_id=q.id AND s.user_id=?) AS times_issued,
                  (SELECT MAX(i.issued_at) FROM session_items i JOIN practice_sessions s ON s.id=i.session_id
                    WHERE i.question_id=q.id AND s.user_id=?) AS last_issued
                FROM questions q JOIN knowledge_points k ON k.id=q.knowledge_point_id
                WHERE k.enabled=1 AND q.review_status='APPROVED'
                  AND NOT EXISTS (SELECT 1 FROM session_items i WHERE i.session_id=? AND i.question_id=q.id)
                  AND (?<>'SPECIAL' OR (k.code=? AND q.difficulty=?))
                  AND (?<>'WRONG' OR (SELECT a.is_correct FROM answer_attempts a
                      JOIN session_items i ON i.id=a.item_id JOIN practice_sessions s ON s.id=i.session_id
                      WHERE i.question_id=q.id AND i.status='ANSWERED' AND s.user_id=?
                      ORDER BY a.submitted_at DESC,a.id DESC LIMIT 1)=0)
                ORDER BY times_issued,last_issued,q.code
                """;
        return list(sql, rs -> new Candidate(rs.getLong("id"), rs.getString("code"), rs.getLong("knowledge_point_id"),
                rs.getString("chapter_code"), rs.getString("question_type"), rs.getString("difficulty"),
                rs.getInt("revision"), rs.getLong("times_issued"), instant(rs, "last_issued")),
                user, user, sid, mode, scope.path("chapterCode").asText(), scope.path("difficulty").asText(), mode, user);
    }

    Question lockQuestion(long id) throws SQLException {
        return one("""
                SELECT q.revision,q.knowledge_point_id,k.code,q.question_type,q.stem,q.options_json,
                       q.answer_keys_json,q.explanation,q.difficulty
                FROM questions q JOIN knowledge_points k ON k.id=q.knowledge_point_id
                WHERE q.id=? AND q.review_status='APPROVED' AND k.enabled=1
                FOR SHARE OF q,k
                """, rs -> new Question(rs.getInt(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                rs.getString(5), json(rs.getString(6)), json(rs.getString(7)), rs.getString(8), rs.getString(9)), id);
    }

    long start(long user, String mode, JsonNode scope, int target, Instant now) throws SQLException {
        return insert("""
                INSERT INTO practice_sessions (user_id,mode,scope_json,target_count,started_at) VALUES (?,?,?,?,?)
                """, user, mode, scope.toString(), target, utc(now));
    }

    int nextSequence(long sid) throws SQLException {
        return one("SELECT COALESCE(MAX(sequence_no),0)+1 FROM session_items WHERE session_id=?",
                rs -> rs.getInt(1), sid);
    }

    long issue(long sid, long question, Question q, int sequence, JsonNode visible, JsonNode grading,
               JsonNode context, JsonNode recommendation, Instant now) throws SQLException {
        return insert("""
                INSERT INTO session_items (session_id,question_id,knowledge_point_id,sequence_no,question_revision,
                    public_snapshot,grading_snapshot,context_snapshot,recommendation_snapshot,issued_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, sid, question, q.chapter(), sequence, q.revision(), visible.toString(), grading.toString(),
                context.toString(), recommendation.toString(), utc(now));
    }

    void advance(Session session, String status, int completed, String reason, Instant ended) throws SQLException {
        update("""
                UPDATE practice_sessions SET status=?,completed_count=?,end_reason=?,ended_at=?,version=version+1
                WHERE id=? AND status='ACTIVE' AND version=?
                """, status, completed, reason, utc(ended), session.id(), session.version());
    }

    void resolve(Item item, String status, Instant when) throws SQLException {
        update("UPDATE session_items SET status=?,resolved_at=? WHERE id=? AND status='ISSUED'",
                status, utc(when), item.id());
    }

    long answer(Item item, List<String> keys, boolean correct, ModelDelta delta, String scoringVersion, Instant now)
            throws SQLException {
        return insert("""
                INSERT INTO answer_attempts (item_id,selected_keys_json,is_correct,outcome_y,challenge_c,reward_r,
                   scoring_version,reward_version,model_version_before,model_version_after,submitted_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, item.id(), mapper.valueToTree(keys).toString(), correct, correct ? 1 : 0, delta.challenge(),
                delta.reward(), scoringVersion, delta.rewardVersion(), delta.beforeVersion(), delta.afterVersion(), utc(now));
    }

    Model model(long user, long chapter, boolean lock) throws SQLException {
        return one("""
                SELECT version,effective_updates,feature_version,policy_version,a_matrix_json,b_vector_json
                FROM linucb_model_states WHERE user_id=? AND knowledge_point_id=?
                """ + (lock ? " FOR UPDATE" : ""),
                rs -> new Model(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        json(rs.getString(5)), json(rs.getString(6))), user, chapter);
    }

    void saveModel(long user, long chapter, Model current, ModelDelta delta, Instant now) throws SQLException {
        if (current == null) {
            update("""
                    INSERT INTO linucb_model_states (user_id,knowledge_point_id,feature_version,policy_version,
                        a_matrix_json,b_vector_json,effective_updates,version,created_at,updated_at)
                    VALUES (?,?,?,?,?,?,1,?,?,?)
                    """, user, chapter, delta.featureVersion(), delta.policyVersion(), delta.matrix().toString(),
                    delta.vector().toString(), delta.afterVersion(), utc(now), utc(now));
        } else {
            update("""
                    UPDATE linucb_model_states SET a_matrix_json=?,b_vector_json=?,effective_updates=effective_updates+1,
                      version=?,updated_at=? WHERE user_id=? AND knowledge_point_id=? AND version=?
                    """, delta.matrix().toString(), delta.vector().toString(), delta.afterVersion(), utc(now),
                    user, chapter, current.version());
        }
    }

    List<Event> recent(long user, Instant now) throws SQLException {
        return list("""
                WITH events AS (
                    SELECT a.id,i.knowledge_point_id,a.submitted_at,a.is_correct,
                      ROW_NUMBER() OVER (ORDER BY a.submitted_at DESC,a.id DESC) AS global_rank,
                      ROW_NUMBER() OVER (PARTITION BY i.knowledge_point_id ORDER BY a.submitted_at DESC,a.id DESC) AS chapter_rank
                    FROM answer_attempts a JOIN session_items i ON i.id=a.item_id
                    JOIN practice_sessions s ON s.id=i.session_id
                    WHERE s.user_id=? AND i.status='ANSWERED'
                ) SELECT * FROM events WHERE global_rank<=20 OR chapter_rank<=5 OR submitted_at>?
                ORDER BY submitted_at DESC,id DESC
                """, rs -> new Event(rs.getLong(1), rs.getLong(2), instant(rs, "submitted_at"), rs.getBoolean(4)),
                user, utc(now));
    }

    List<Exposure> exposures(long user) throws SQLException {
        return list("""
                SELECT i.knowledge_point_id,COUNT(*),MAX(i.issued_at) AS last_issued FROM session_items i
                JOIN practice_sessions s ON s.id=i.session_id
                WHERE s.user_id=? AND s.mode='SMART' GROUP BY i.knowledge_point_id
                """, rs -> new Exposure(rs.getLong(1), rs.getLong(2), instant(rs, "last_issued")), user);
    }

    List<Totals> totals(long user) throws SQLException {
        return list("""
                SELECT i.knowledge_point_id,COUNT(*),SUM(a.is_correct) FROM answer_attempts a
                JOIN session_items i ON i.id=a.item_id JOIN practice_sessions s ON s.id=i.session_id
                WHERE s.user_id=? AND i.status='ANSWERED' GROUP BY i.knowledge_point_id
                """, rs -> new Totals(rs.getLong(1), rs.getLong(2), rs.getLong(3)), user);
    }

    FeedbackRecord feedback(long user, long sid) throws SQLException {
        return one("""
                SELECT a.id AS attempt_id,i.id AS item_id,c.response_body_json FROM answer_attempts a
                JOIN session_items i ON i.id=a.item_id
                JOIN command_idempotency c ON c.user_id=? AND c.command_type='SUBMIT' AND c.resource_id=i.id
                WHERE i.session_id=? AND i.status='ANSWERED'
                ORDER BY a.submitted_at DESC,a.id DESC LIMIT 1
                """, rs -> new FeedbackRecord(rs.getLong(1), rs.getLong(2), json(rs.getString(3))), user, sid);
    }

    RecordPage history(long user, Long session, int limit, long offset) throws SQLException {
        String sessionFilter = session == null ? "" : " AND s.id=?";
        Long total = one("SELECT COUNT(*) " + OWNED_ITEMS + sessionFilter, rs -> rs.getLong(1),
                session == null ? new Object[]{user} : new Object[]{user, session});
        if (total <= offset) {
            return new RecordPage(total, List.of());
        }
        String sql = "SELECT " + RECORD_COLUMNS + """
                FROM practice_sessions s JOIN session_items i ON i.session_id=s.id
                LEFT JOIN answer_attempts a ON a.item_id=i.id AND i.status='ANSWERED'
                """ + FEEDBACK_JOIN + "WHERE s.user_id=?" + sessionFilter
                + " ORDER BY i.issued_at DESC,i.id DESC LIMIT ? OFFSET ?";
        return new RecordPage(total, list(sql, this::recordedItem,
                session == null ? new Object[]{user, limit, offset} : new Object[]{user, session, limit, offset}));
    }

    RecordPage mistakes(long user, int limit, long offset) throws SQLException {
        Long total = one(ACTIVE_MISTAKES + "SELECT COUNT(*) FROM active_mistakes", rs -> rs.getLong(1), user);
        if (total <= offset) {
            return new RecordPage(total, List.of());
        }
        String sql = ACTIVE_MISTAKES + "SELECT " + RECORD_COLUMNS + """
                FROM active_mistakes a JOIN session_items i ON i.id=a.item_id
                JOIN practice_sessions s ON s.id=i.session_id
                """ + FEEDBACK_JOIN + "ORDER BY a.submitted_at DESC,a.id DESC LIMIT ? OFFSET ?";
        return new RecordPage(total, list(sql, this::recordedItem, user, limit, offset));
    }

    List<ChapterCounts> chapterCounts(long user) throws SQLException {
        return list("""
                SELECT k.id,COALESCE(c.attempts,0),COALESCE(c.correct,0),COALESCE(c.issued,0),
                       COALESCE(c.smart_issued,0),COALESCE(c.skipped,0)
                FROM knowledge_points k LEFT JOIN (
                    SELECT i.knowledge_point_id,COUNT(a.id) AS attempts,
                           COUNT(CASE WHEN a.is_correct=1 THEN 1 END) AS correct,
                           COUNT(*) AS issued,COUNT(CASE WHEN s.mode='SMART' THEN 1 END) AS smart_issued,
                           COUNT(CASE WHEN i.status='SKIPPED' THEN 1 END) AS skipped
                    FROM practice_sessions s JOIN session_items i ON i.session_id=s.id
                    LEFT JOIN answer_attempts a ON a.item_id=i.id AND i.status='ANSWERED'
                    WHERE s.user_id=? GROUP BY i.knowledge_point_id
                ) c ON c.knowledge_point_id=k.id
                ORDER BY k.id
                """, rs -> new ChapterCounts(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                rs.getLong(5), rs.getLong(6)), user);
    }

    private RecordedItem recordedItem(ResultSet rs) throws SQLException {
        long item = rs.getLong("item_id");
        String status = rs.getString("status");
        FeedbackRecord feedback = null;
        boolean correct = false;
        if ("ANSWERED".equals(status)) {
            long attempt = rs.getLong("attempt_id");
            String body = rs.getString("response_body_json");
            correct = rs.getBoolean("is_correct");
            if (attempt <= 0 || body == null || rs.wasNull()) {
                throw PracticeFailure.internal();
            }
            feedback = new FeedbackRecord(attempt, item, json(body));
        }
        return new RecordedItem(item, rs.getLong("session_id"), rs.getString("mode"), status,
                instant(rs, "issued_at"), rs.getLong("question_id"), rs.getInt("question_revision"),
                json(rs.getString("public_snapshot")), feedback, correct);
    }

    Long attemptId(long item) throws SQLException {
        return one("SELECT id FROM answer_attempts WHERE item_id=?", rs -> rs.getLong(1), item);
    }

    private JsonNode json(String raw) {
        try {
            return mapper.readTree(raw);
        } catch (JsonProcessingException malformed) {
            throw PracticeFailure.internal();
        }
    }

    private PreparedStatement prepare(String sql, int keys, Object... args) throws SQLException {
        budget.limit(connection);
        PreparedStatement statement = connection.prepareStatement(sql, keys);
        try {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            budget.limit(statement);
            return statement;
        } catch (SQLException | RuntimeException failure) {
            try {
                statement.close();
            } catch (SQLException close) {
                failure.addSuppressed(close);
            }
            throw failure;
        }
    }

    private <T> List<T> list(String sql, Read<T> read, Object... args) throws SQLException {
        try (var statement = prepare(sql, Statement.NO_GENERATED_KEYS, args);
             var rs = statement.executeQuery()) {
            List<T> rows = new ArrayList<>();
            while (rs.next()) {
                rows.add(read.row(rs));
            }
            return rows;
        }
    }

    private <T> T one(String sql, Read<T> read, Object... args) throws SQLException {
        List<T> rows = list(sql, read, args);
        if (rows.size() > 1) {
            throw PracticeFailure.internal();
        }
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void update(String sql, Object... args) throws SQLException {
        try (var statement = prepare(sql, Statement.NO_GENERATED_KEYS, args)) {
            if (statement.executeUpdate() != 1) {
                throw PracticeFailure.internal();
            }
        }
    }

    private long insert(String sql, Object... args) throws SQLException {
        try (var statement = prepare(sql, Statement.RETURN_GENERATED_KEYS, args)) {
            if (statement.executeUpdate() != 1) {
                throw PracticeFailure.internal();
            }
            try (var keys = statement.getGeneratedKeys()) {
                if (!keys.next() || keys.getLong(1) <= 0) {
                    throw PracticeFailure.internal();
                }
                return keys.getLong(1);
            }
        }
    }

    private static LocalDateTime utc(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        LocalDateTime value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    @FunctionalInterface
    interface Read<T> {
        T row(ResultSet rs) throws SQLException;
    }

    record Account(String role, String status) {}
    record Session(long id, String mode, JsonNode scope, String status, int target, int completed, long version,
                   Instant started, Instant ended) {}
    record Item(long id, long session, long question, long chapter, int revision, int sequence, String status, Instant issued,
                JsonNode visible, JsonNode grading, JsonNode context, JsonNode recommendation) {}
    record Question(int revision, long chapter, String chapterCode, String type, String stem, JsonNode options,
                    JsonNode answer, String explanation, String difficulty) {}
    record Saved(byte[] fingerprint, String version, int status, JsonNode body, long resource) {}
    record FeedbackRecord(long attempt, long item, JsonNode body) {}
    record RecordedItem(long item, long session, String mode, String status, Instant issued, long question,
                        int revision, JsonNode visible, FeedbackRecord feedback, boolean correct) {}
    record RecordPage(long total, List<RecordedItem> items) {}
    record ChapterCounts(long chapter, long attempts, long correct, long issued, long smartIssued, long skipped) {}
}
