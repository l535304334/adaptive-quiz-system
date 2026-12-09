package app.quiz.practice;

import app.quiz.auth.Actor;
import app.quiz.auth.Role;
import app.quiz.recommendation.PracticeRecommendation;
import app.quiz.recommendation.PracticeRecommendation.Candidate;
import app.quiz.recommendation.PracticeRecommendation.IssueInput;
import app.quiz.recommendation.PracticeRecommendation.IssuedContext;
import app.quiz.recommendation.PracticeRecommendation.Model;
import app.quiz.recommendation.PracticeRecommendation.ModelDelta;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
@ConditionalOnProperty(name = "QUIZ_PRACTICE_DB_ENABLED", havingValue = "true")
class PracticeService {
    private final PracticeTransactions transactions;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final ObjectProvider<PracticeRecommendation> recommendation;

    PracticeService(PracticeTransactions transactions, ObjectMapper mapper, Clock clock,
                    ObjectProvider<PracticeRecommendation> recommendation) {
        this.transactions = transactions;
        this.mapper = mapper;
        this.clock = clock;
        this.recommendation = recommendation;
    }

    Result execute(Actor actor, PracticeCommand command, long deadline) {
        requireLearner(actor);
        return transactions.run(deadline, false, (connection, budget) ->
                execute(new PracticeStore(connection, budget, mapper), actor, command));
    }

    Result execute(PracticeStore store, Actor actor, PracticeCommand command) throws SQLException {
        long user = actor.id();
        PracticeStore.Session session;
        PracticeStore.Item item;
        PracticeStore.Saved saved;
        // A repeat may be recovering a lost COMMIT even when the server has no local record of the first attempt.
        try {
            verifyAccount(store.account(user, true));
            session = command.session() == 0 ? null : requirePresent(store.session(user, command.session(), true));
            item = command.item() == 0 ? null : requirePresent(store.item(command.session(), command.item(), true));
            saved = store.saved(user, command);
        } catch (SQLException failure) {
            if (failure.getErrorCode() == 1205 || failure.getSQLState() != null && failure.getSQLState().startsWith("08")) {
                var unknown = PracticeFailure.unknown();
                unknown.initCause(failure);
                throw unknown;
            }
            throw failure;
        } catch (PracticeFailure failure) {
            if ("INTERNAL_ERROR".equals(failure.code)) {
                throw PracticeFailure.unknown();
            }
            throw failure;
        }
        boolean multiple = command.type() == PracticeCommand.Type.SUBMIT
                && "MULTIPLE".equals(item.visible().path("type").asText());
        byte[] fingerprint = command.fingerprint(multiple);
        if (saved != null) {
            if (!"1".equals(saved.version())) {
                throw PracticeFailure.internal();
            }
            if (!MessageDigest.isEqual(saved.fingerprint(), fingerprint)) {
                throw PracticeFailure.conflict("IDEMPOTENCY_CONFLICT");
            }
            return replay(store, user, command, item, saved);
        }

        Instant now = now();
        if (session != null && !"ACTIVE".equals(session.status()) && command.type() != PracticeCommand.Type.END) {
            throw PracticeFailure.conflict("SESSION_TERMINAL");
        }
        if (item != null && !"ISSUED".equals(item.status())) {
            throw PracticeFailure.conflict("ITEM_NOT_ISSUED");
        }
        Result result = switch (command.type()) {
            case START -> start(store, user, command.payload(), now);
            case ISSUE -> issue(store, user, session, now);
            case SUBMIT -> submit(store, user, session, item, command.payload(), now);
            case SKIP -> {
                store.resolve(item, "SKIPPED", resolvedAt(item, now));
                store.advance(session, "ACTIVE", session.completed(), null, null);
                yield new Result(200, item.id(), view(requirePresent(store.session(user, session.id(), false)), null, null));
            }
            case END -> end(store, user, session, now);
        };
        store.save(user, command, fingerprint, result, now());
        return result;
    }

    PracticeViews.Session recover(Actor actor, Long sid, long deadline) {
        requireLearner(actor);
        return transactions.run(deadline, true, (connection, budget) -> {
            var store = new PracticeStore(connection, budget, mapper);
            verifyAccount(store.account(actor.id(), false));
            PracticeStore.Session session = sid == null ? store.active(actor.id(), false)
                    : requirePresent(store.session(actor.id(), sid, false));
            if (session == null) {
                return null;
            }
            PracticeStore.Item pending = "ACTIVE".equals(session.status()) ? store.pending(session.id(), false) : null;
            PracticeStore.FeedbackRecord record = store.feedback(actor.id(), session.id());
            PracticeViews.Feedback feedback = record == null ? null : recordedFeedback(mapper, record, session.id());
            return view(session, pending, feedback);
        });
    }

    private Result start(PracticeStore store, long user, JsonNode payload, Instant now) throws SQLException {
        String mode = payload.path("mode").textValue();
        JsonNode scope = payload.path("scope");
        if (store.active(user, true) != null) {
            throw PracticeFailure.conflict("ACTIVE_SESSION_EXISTS");
        }
        if (!Set.of("SMART", "SPECIAL", "WRONG").contains(mode)
                || "SPECIAL".equals(mode) && (!scope.path("chapterCode").textValue().matches("DS0[1-8]")
                || !Set.of("EASY", "MEDIUM", "HARD").contains(scope.path("difficulty").textValue()))) {
            throw new PracticeFailure(422, "INVALID_SCOPE", "Invalid practice mode or scope");
        }
        int target = payload.path("targetCount").intValue();
        int available = store.candidates(user, 0, mode, scope).size();
        if (available < target) {
            throw new PracticeFailure(422, "INSUFFICIENT_CANDIDATES", "Eligible question count: " + available);
        }
        long sid = store.start(user, mode, scope, target, now);
        return new Result(201, sid, view(requirePresent(store.session(user, sid, false)), null, null));
    }

    private Result issue(PracticeStore store, long user, PracticeStore.Session session, Instant now) throws SQLException {
        PracticeStore.Item pending = store.pending(session.id(), true);
        if (pending != null) {
            return new Result(200, pending.id(), new PracticeViews.Issued("ITEM", itemView(pending)));
        }
        List<Candidate> candidates = store.candidates(user, session.id(), session.mode(), session.scope());
        if (candidates.isEmpty()) {
            store.advance(session, "EXHAUSTED", session.completed(), "CANDIDATE_EXHAUSTED", endedAt(session, now));
            var exhausted = requirePresent(store.session(user, session.id(), false));
            return new Result(200, session.id(), new PracticeViews.Exhausted("EXHAUSTED", view(exhausted, null, null)));
        }

        PracticeRecommendation policy = policy();
        var recent = store.recent(user, now);
        if (recent.stream().anyMatch(event -> event.submittedAt().isAfter(now))) {
            throw numerical(new PracticeRecommendation.NumericalFailure("Effective attempt was submitted after issue time"));
        }
        var models = new HashMap<Long, Model>();
        for (long chapter : candidates.stream().map(Candidate::chapterId).distinct().toList()) {
            Model state = store.model(user, chapter, false);
            if (state != null) {
                models.put(chapter, state);
            }
        }
        var input = new IssueInput(user, session.mode(), session.scope().deepCopy(),
                List.copyOf(candidates), List.copyOf(recent), List.copyOf(store.totals(user)),
                List.copyOf(store.exposures(user)), java.util.Map.copyOf(models), now);
        PracticeRecommendation.IssuePlan plan;
        try {
            plan = policy.planIssue(input);
        } catch (PracticeRecommendation.NumericalFailure failure) {
            throw numerical(failure);
        }
        if (plan == null) {
            throw numerical();
        }
        Candidate chosen = candidates.stream().filter(q -> q.id() == plan.questionId()
                && q.revision() == plan.revision()).findFirst().orElseThrow(PracticeFailure::candidateChanged);
        if (!"SMART".equals(session.mode()) && chosen.id() != candidates.get(0).id()) {
            throw numerical();
        }
        PracticeStore.Question q = store.lockQuestion(chosen.id());
        if (q == null || q.revision() != chosen.revision() || q.chapter() != chosen.chapterId()
                || !q.chapterCode().equals(chosen.chapterCode()) || !q.type().equals(chosen.type())
                || !q.difficulty().equals(chosen.difficulty())) {
            throw PracticeFailure.candidateChanged();
        }
        long modelVersion = models.containsKey(q.chapter()) ? models.get(q.chapter()).version() : 0;
        validateSnapshots(plan.contextSnapshot(), plan.recommendationSnapshot(), session, q.chapterCode(), q.difficulty(), now);
        var evidence = plan.recommendationSnapshot().path("questionOrderEvidence");
        if (plan.recommendationSnapshot().path("modelVersion").longValue() != modelVersion
                || !chosen.code().equals(evidence.path("questionCode").asText())
                || chosen.issuedCount() != evidence.path("issuedCount").longValue()
                || !java.util.Objects.equals(chosen.lastIssuedAt(), optionalInstant(evidence.path("lastIssuedAt")))) {
            throw numerical();
        }
        var visible = mapper.createObjectNode().put("schemaVersion", 1).put("type", q.type())
                .put("stem", q.stem()).put("chapterCode", q.chapterCode()).put("difficulty", q.difficulty());
        var safeOptions = visible.putArray("options");
        for (PracticeViews.Option option : options(q.options())) {
            safeOptions.addObject().put("key", option.key()).put("text", option.text());
        }
        var grading = mapper.createObjectNode().put("schemaVersion", 1).put("explanation", q.explanation())
                .put("scoringVersion", "1").put("sourceRevision", q.revision());
        grading.set("correctAnswer", q.answer());
        gradingKeys(q.type(), q.answer(), options(q.options()));
        if (q.explanation() == null || q.explanation().isBlank()) {
            throw PracticeFailure.candidateChanged();
        }

        long iid = store.issue(session.id(), chosen.id(), q, store.nextSequence(session.id()), visible, grading,
                plan.contextSnapshot(), plan.recommendationSnapshot(), now);
        store.advance(session, "ACTIVE", session.completed(), null, null);
        return new Result(200, iid, new PracticeViews.Issued("ITEM", itemView(requirePresent(store.item(session.id(), iid, false)))));
    }

    private Result submit(PracticeStore store, long user, PracticeStore.Session session, PracticeStore.Item item,
                          JsonNode payload, Instant now) throws SQLException {
        verifySnapshot(item.visible());
        verifySnapshot(item.grading());
        validateSnapshots(item.context(), item.recommendation(), session, item.visible().path("chapterCode").asText(),
                item.visible().path("difficulty").asText(), item.issued());
        if (item.grading().path("sourceRevision").asInt(-1) != item.revision()
                || !"1".equals(item.grading().path("scoringVersion").asText())) {
            throw PracticeFailure.internal();
        }
        String type = item.visible().path("type").asText();
        List<PracticeViews.Option> options = options(item.visible().path("options"));
        List<String> correct = gradingKeys(type, item.grading().path("correctAnswer"), options);
        List<String> selected;
        if ("TRUE_FALSE".equals(type) && payload.path("answer").isBoolean()) {
            selected = List.of(payload.path("answer").asText());
        } else if (!"TRUE_FALSE".equals(type) && payload.path("selectedKeys").isArray()) {
            selected = keys(payload.get("selectedKeys"));
            if (!validKeys(selected, options) || "SINGLE".equals(type) && selected.size() != 1) {
                throw invalidAnswer();
            }
        } else {
            throw invalidAnswer();
        }
        boolean isCorrect = new HashSet<>(selected).equals(new HashSet<>(correct));
        Instant submitted = resolvedAt(item, now);
        Model model = store.model(user, item.chapter(), true);
        var issued = new IssuedContext(item.context().deepCopy(), item.visible().path("difficulty").asText(),
                item.recommendation().path("policyVersion").asText());
        ModelDelta delta;
        try {
            delta = policy().planUpdate(model, issued, isCorrect);
        } catch (PracticeRecommendation.NumericalFailure failure) {
            throw numerical(failure);
        }
        validateDelta(model, delta, isCorrect);
        if (!delta.featureVersion().equals(item.context().path("featureVersion").asText())
                || !delta.policyVersion().equals(item.recommendation().path("policyVersion").asText())) {
            throw numerical();
        }
        String explanation = requiredText(item.grading().path("explanation"));

        long attempt = store.answer(item, selected, isCorrect, delta, "1", submitted);
        store.saveModel(user, item.chapter(), model, delta, submitted);
        store.resolve(item, "ANSWERED", submitted);
        int completed = session.completed() + 1;
        boolean done = completed == session.target();
        String status = done ? "COMPLETED" : "ACTIVE";
        store.advance(session, status, completed, done ? "TARGET_REACHED" : null, done ? endedAt(session, submitted) : null);
        return new Result(200, item.id(), new PracticeViews.Feedback(id(item.id()), id(attempt), selected, isCorrect,
                correct, explanation, submitted.toString(), new PracticeViews.Progress(id(session.id()), status,
                session.target(), completed)));
    }

    private Result end(PracticeStore store, long user, PracticeStore.Session session, Instant now) throws SQLException {
        if ("ACTIVE".equals(session.status())) {
            PracticeStore.Item item = store.pending(session.id(), true);
            if (item != null) {
                store.resolve(item, "CANCELLED", resolvedAt(item, now));
            }
            store.advance(session, "FINISHED", session.completed(), "USER_REQUEST", endedAt(session, now));
            session = requirePresent(store.session(user, session.id(), false));
        }
        return new Result(200, session.id(), view(session, null, null));
    }

    private Result replay(PracticeStore store, long user, PracticeCommand command, PracticeStore.Item lockedItem,
                          PracticeStore.Saved saved) throws SQLException {
        long sid = command.session();
        long resource = saved.resource();
        if (saved.status() != (command.type() == PracticeCommand.Type.START ? 201 : 200)) {
            throw PracticeFailure.missing();
        }
        Object original = switch (command.type()) {
            case START -> {
                requirePresent(store.session(user, resource, false));
                yield replaySession(saved.body(), resource);
            }
            case END -> {
                if (resource != sid) {
                    throw PracticeFailure.missing();
                }
                yield replaySession(saved.body(), sid);
            }
            case ISSUE -> {
                String kind = saved.body().path("kind").asText();
                if ("EXHAUSTED".equals(kind) && resource == sid) {
                    var view = replaySession(saved.body().path("session"), sid);
                    if (!"EXHAUSTED".equals(view.status())) {
                        throw PracticeFailure.missing();
                    }
                    yield new PracticeViews.Exhausted(kind, view);
                }
                if (!"ITEM".equals(kind)) {
                    throw PracticeFailure.missing();
                }
                var item = requirePresent(store.item(sid, resource, false));
                var view = decode(saved.body().path("item"), PracticeViews.Item.class);
                if (!id(resource).equals(view.itemId()) || !id(sid).equals(view.sessionId())
                        || view.question() == null || !id(item.question()).equals(view.question().questionId())
                        || !"ISSUED".equals(view.status())) {
                    throw PracticeFailure.missing();
                }
                yield new PracticeViews.Issued(kind, view);
            }
            case SKIP -> {
                if (resource != command.item()) {
                    throw PracticeFailure.missing();
                }
                yield replaySession(saved.body(), sid);
            }
            case SUBMIT -> {
                if (resource != command.item() || !"ANSWERED".equals(lockedItem.status())) {
                    throw PracticeFailure.missing();
                }
                var feedback = decode(saved.body(), PracticeViews.Feedback.class);
                if (!id(resource).equals(feedback.itemId()) || feedback.progress() == null
                        || !id(sid).equals(feedback.progress().sessionId())
                        || !id(requirePresent(store.attemptId(resource))).equals(feedback.attemptId())) {
                    throw PracticeFailure.missing();
                }
                yield feedback;
            }
        };
        return new Result(saved.status(), resource, original);
    }

    private PracticeViews.Session replaySession(JsonNode body, long sid) {
        PracticeViews.Session view = decode(body, PracticeViews.Session.class);
        if (!id(sid).equals(view.sessionId()) || view.pendingItem() != null || view.lastFeedback() != null) {
            throw PracticeFailure.missing();
        }
        return view;
    }

    private <T> T decode(JsonNode value, Class<T> type) {
        return decode(mapper, value, type);
    }

    private static <T> T decode(ObjectMapper mapper, JsonNode value, Class<T> type) {
        if (!value.isObject()) {
            throw PracticeFailure.missing();
        }
        try {
            return mapper.readerFor(type).without(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue(value.traverse(mapper));
        } catch (java.io.IOException invalid) {
            throw PracticeFailure.missing();
        }
    }

    static PracticeViews.Feedback recordedFeedback(ObjectMapper mapper, PracticeStore.FeedbackRecord record, long session) {
        PracticeViews.Feedback feedback = decode(mapper, record.body(), PracticeViews.Feedback.class);
        if (!id(record.attempt()).equals(feedback.attemptId()) || !id(record.item()).equals(feedback.itemId())
                || feedback.progress() == null || !id(session).equals(feedback.progress().sessionId())) {
            throw PracticeFailure.internal();
        }
        return feedback;
    }

    private static PracticeViews.Session view(PracticeStore.Session session, PracticeStore.Item pending,
                                               PracticeViews.Feedback feedback) {
        return new PracticeViews.Session(id(session.id()), session.mode(), session.status(), session.version(),
                session.target(), session.completed(), session.started().toString(),
                session.ended() == null ? null : session.ended().toString(), pending == null ? null : itemView(pending), feedback);
    }

    private static PracticeViews.Item itemView(PracticeStore.Item item) {
        return new PracticeViews.Item(id(item.id()), id(item.session()), item.sequence(), item.status(),
                item.issued().toString(), questionView(item.question(), item.revision(), item.visible()));
    }

    static PracticeViews.Question questionView(long question, int revision, JsonNode visible) {
        verifySnapshot(visible);
        return new PracticeViews.Question(id(question), revision, requiredText(visible.path("type")),
                requiredText(visible.path("stem")), options(visible.path("options")),
                requiredText(visible.path("chapterCode")), requiredText(visible.path("difficulty")));
    }

    private static List<PracticeViews.Option> options(JsonNode array) {
        if (!array.isArray() || array.isEmpty()) {
            throw PracticeFailure.internal();
        }
        List<PracticeViews.Option> options = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode row : array) {
            String key = requiredText(row.path("key"));
            if (!key.matches("[A-Za-z0-9_-]+") || !seen.add(key)) {
                throw PracticeFailure.internal();
            }
            options.add(new PracticeViews.Option(key, requiredText(row.path("text"))));
        }
        return List.copyOf(options);
    }

    private static List<String> gradingKeys(String type, JsonNode value, List<PracticeViews.Option> options) {
        if ("TRUE_FALSE".equals(type) && value.isBoolean()
                && Set.copyOf(options.stream().map(PracticeViews.Option::key).toList()).equals(Set.of("true", "false"))) {
            return List.of(value.asText());
        }
        if (Set.of("SINGLE", "MULTIPLE").contains(type) && value.isArray()) {
            List<String> keys = keys(value);
            if (validKeys(keys, options) && (!"SINGLE".equals(type) || keys.size() == 1)) {
                return keys;
            }
        }
        throw PracticeFailure.internal();
    }

    private static List<String> keys(JsonNode array) {
        var list = new ArrayList<String>();
        for (JsonNode member : array) {
            if (!member.isTextual()) {
                throw PracticeFailure.internal();
            }
            list.add(member.textValue());
        }
        return List.copyOf(list);
    }

    private static boolean validKeys(List<String> keys, List<PracticeViews.Option> options) {
        return !keys.isEmpty() && new HashSet<>(keys).size() == keys.size()
                && options.stream().map(PracticeViews.Option::key).toList().containsAll(keys);
    }

    private static String requiredText(JsonNode value) {
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw PracticeFailure.internal();
        }
        return value.textValue();
    }

    private static void verifySnapshot(JsonNode value) {
        if (value == null || !value.isObject() || !value.path("schemaVersion").isIntegralNumber()
                || !value.path("schemaVersion").canConvertToInt()
                || value.path("schemaVersion").intValue() != 1) {
            throw PracticeFailure.internal();
        }
    }

    private static void validateSnapshots(JsonNode context, JsonNode details, PracticeStore.Session session,
                                          String chapter, String difficulty, Instant issued) {
        verifySnapshot(context);
        verifySnapshot(details);
        String mode = session.mode();
        JsonNode vector = context.path("x");
        JsonNode params = context.path("parameters");
        JsonNode target = details.path("targetDifficulty");
        JsonNode evidence = details.path("questionOrderEvidence");
        JsonNode arms = details.path("eligibleArms");
        if (!finiteVector(vector) || !unit(context.path("qBefore")) || vector.get(0).doubleValue() != 1
                || vector.get(3).doubleValue() != context.path("qBefore").doubleValue()
                || !issued.equals(optionalInstant(context.path("asOf"))) || !version(context.path("featureVersion").textValue())
                || !number(params.path("recent_global_window"), 20) || !number(params.path("recent_arm_window"), 5)
                || !number(params.path("prior_mu"), 0.5) || !number(params.path("prior_kappa"), 4)
                || !number(params.path("count_scale"), 10) || !number(params.path("elapsed_days_scale"), 3)
                || !number(params.path("unseen_arm_elapsed_feature"), 0.5)
                || !mode.equals(details.path("mode").asText()) || !chapter.matches("DS0[1-8]")
                || !chapter.equals(details.path("chosenChapter").asText()) || !difficulty(details.path("actualDifficulty"))
                || !difficulty.equals(details.path("actualDifficulty").asText())
                || !counter(details.path("modelVersion")) || !version(details.path("policyVersion").textValue())
                || !counter(evidence.path("issuedCount")) || !evidence.path("questionCode").isTextual()
                || evidence.path("questionCode").asText().isBlank() || !difficulty.equals(evidence.path("actualDifficulty").asText())
                || !evidence.has("lastIssuedAt") || !arms.isArray()) {
            throw numerical();
        }
        Instant lastIssued = optionalInstant(evidence.get("lastIssuedAt"));
        if (lastIssued != null && lastIssued.isAfter(issued)
                || (evidence.path("issuedCount").longValue() == 0) != (lastIssued == null)) {
            throw numerical();
        }
        if ("SMART".equals(mode)) {
            var seen = new HashSet<String>();
            for (JsonNode arm : arms) {
                String code = arm.path("chapterCode").asText();
                JsonNode score = arm.path("score");
                if (!code.matches("DS0[1-8]") || !seen.add(code) || !finiteVector(arm.path("x"))
                        || !score.isNumber() || !Double.isFinite(score.doubleValue())
                        || !counter(arm.path("modelVersion")) || !counter(arm.path("smartIssueCount"))
                        || code.equals(chapter) && (!arm.path("x").equals(vector)
                        || arm.path("modelVersion").longValue() != details.path("modelVersion").longValue())) {
                    throw numerical();
                }
            }
            if (!difficulty(target) || !seen.contains(chapter)) {
                throw numerical();
            }
        } else if (!arms.isEmpty() || ("SPECIAL".equals(mode)
                ? !target.isTextual() || !target.asText().equals(session.scope().path("difficulty").asText())
                : !target.isNull())) {
            throw numerical();
        }
    }

    private static boolean counter(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0;
    }

    private static boolean number(JsonNode value, double expected) {
        return value.isNumber() && value.doubleValue() == expected;
    }

    private static boolean difficulty(JsonNode value) {
        return value.isTextual() && Set.of("EASY", "MEDIUM", "HARD").contains(value.asText());
    }

    private static Instant optionalInstant(JsonNode value) {
        if (value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw numerical();
        }
        try {
            return Instant.parse(value.asText());
        } catch (java.time.format.DateTimeParseException invalid) {
            throw numerical();
        }
    }

    private static void validateDelta(Model model, ModelDelta delta, boolean correct) {
        long version = model == null ? 0 : model.version();
        if (delta == null || version == Long.MAX_VALUE || delta.beforeVersion() != version || delta.afterVersion() != version + 1
                || !finiteVector(delta.vector()) || delta.matrix() == null || !delta.matrix().isArray() || delta.matrix().size() != 7
                || !Double.isFinite(delta.challenge()) || delta.challenge() < 0 || delta.challenge() > 1
                || !Double.isFinite(delta.reward()) || delta.reward() < 0 || delta.reward() > 1
                || !correct && delta.reward() != 0 || !version(delta.featureVersion()) || !version(delta.policyVersion())
                || !version(delta.rewardVersion())
                || model != null && (!model.featureVersion().equals(delta.featureVersion())
                || !model.policyVersion().equals(delta.policyVersion()))) {
            throw numerical();
        }
        for (JsonNode row : delta.matrix()) {
            if (!finiteVector(row)) {
                throw numerical();
            }
        }
    }

    private static boolean finiteVector(JsonNode value) {
        if (value == null || !value.isArray() || value.size() != 7) {
            return false;
        }
        for (JsonNode element : value) {
            if (!element.isNumber() || !Double.isFinite(element.doubleValue())) {
                return false;
            }
        }
        return true;
    }

    private static boolean unit(JsonNode value) {
        return value.isNumber() && Double.isFinite(value.doubleValue())
                && value.doubleValue() >= 0 && value.doubleValue() <= 1;
    }

    private static boolean version(String value) {
        return value != null && !value.isBlank() && value.length() <= 32;
    }

    private PracticeRecommendation policy() {
        PracticeRecommendation policy = recommendation.getIfAvailable();
        if (policy == null) {
            throw numerical();
        }
        return policy;
    }

    private static PracticeFailure numerical() {
        return new PracticeFailure(503, "NUMERICAL_FAILURE", "Recommendation or model update unavailable");
    }

    private static PracticeFailure numerical(PracticeRecommendation.NumericalFailure cause) {
        PracticeFailure response = numerical();
        response.initCause(cause);
        return response;
    }

    private static PracticeFailure invalidAnswer() {
        return new PracticeFailure(422, "INVALID_ANSWER", "Answer does not match the question");
    }

    static void requireLearner(Actor actor) {
        if (actor == null || !actor.enabled()) {
            throw new PracticeFailure(401, "UNAUTHENTICATED", "Authentication required");
        }
        if (actor.role() != Role.LEARNER) {
            throw new PracticeFailure(403, "FORBIDDEN", "Access denied");
        }
    }

    static void verifyAccount(PracticeStore.Account account) {
        if (account == null || !"ENABLED".equals(account.status())) {
            throw new PracticeFailure(401, "UNAUTHENTICATED", "Authentication required");
        }
        if (!"LEARNER".equals(account.role())) {
            throw new PracticeFailure(403, "FORBIDDEN", "Access denied");
        }
    }

    private static <T> T requirePresent(T value) {
        if (value == null) {
            throw PracticeFailure.missing();
        }
        return value;
    }

    private static String id(long value) {
        return Long.toString(value);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static Instant resolvedAt(PracticeStore.Item item, Instant now) {
        if (now.isBefore(item.issued())) {
            throw numerical();
        }
        return now;
    }

    private static Instant endedAt(PracticeStore.Session session, Instant now) {
        if (now.isBefore(session.started())) {
            throw numerical();
        }
        return now;
    }

    record Result(int status, long resource, Object data) {}
}
