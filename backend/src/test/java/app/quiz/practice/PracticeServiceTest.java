package app.quiz.practice;

import app.quiz.auth.Actor;
import app.quiz.auth.Role;
import app.quiz.recommendation.PracticeRecommendation;
import app.quiz.recommendation.PracticeRecommendation.Candidate;
import app.quiz.recommendation.PracticeRecommendation.ModelDelta;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static app.quiz.practice.PracticeCommand.Type.*;
import static app.quiz.practice.PracticeCommandTest.parse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PracticeServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-15T01:00:00Z");
    private static final Actor LEARNER = new Actor(9, "test_learner", Role.LEARNER, true);
    private final ObjectMapper mapper = new ObjectMapper();
    private final PracticeStore store = mock(PracticeStore.class);
    private final PracticeRecommendation policy = mock(PracticeRecommendation.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<PracticeRecommendation> provider = mock(ObjectProvider.class);
    private final PracticeService service = new PracticeService(null, mapper, Clock.fixed(NOW, ZoneOffset.UTC), provider);
    private final JsonNode scope = mapper.createObjectNode();

    @BeforeEach
    void account() throws Exception {
        when(store.account(9, true)).thenReturn(new PracticeStore.Account("LEARNER", "ENABLED"));
    }

    @Test
    void startUsesCapacityCreatesOnlySessionAndSavesSuccess() throws Exception {
        var command = parse(START, 0, 0, "key", "{\"mode\":\"SMART\",\"scope\":{},\"targetCount\":1}");
        when(store.candidates(9, 0, "SMART", scope)).thenReturn(List.of(candidate()));
        when(store.start(9, "SMART", scope, 1, NOW)).thenReturn(3L);
        when(store.session(9, 3, false)).thenReturn(session("ACTIVE", 0, 0));
        var result = service.execute(store, LEARNER, command);
        assertThat(result.status()).isEqualTo(201);
        assertThat(result.data()).isInstanceOfSatisfying(PracticeViews.Session.class,
                view -> assertThat(view.pendingItem()).isNull());
        var order = inOrder(store);
        order.verify(store).account(9, true);
        order.verify(store).saved(9, command);
        order.verify(store).active(9, true);
        order.verify(store).candidates(9, 0, "SMART", scope);
        order.verify(store).start(9, "SMART", scope, 1, NOW);
        order.verify(store).save(eq(9L), eq(command), aryEq(command.fingerprint(false)), eq(result), eq(NOW));
        verifyNoInteractions(provider);
    }

    @Test
    void startInsufficientCapacityLeavesNoSuccessKeyOrSession() throws Exception {
        var command = parse(START, 0, 0, "key", "{\"mode\":\"SMART\",\"scope\":{},\"targetCount\":1}");
        when(store.candidates(9, 0, "SMART", scope)).thenReturn(List.of());
        assertThatThrownBy(() -> service.execute(store, LEARNER, command))
                .isInstanceOfSatisfying(PracticeFailure.class, f -> {
                    assertThat(f.code).isEqualTo("INSUFFICIENT_CANDIDATES");
                    assertThat(f.status).isEqualTo(422);
                    assertThat(f.getMessage()).endsWith("0");
                });
        verify(store, never()).start(anyLong(), anyString(), any(), anyInt(), any());
        verify(store, never()).save(anyLong(), any(), any(), any(), any());
    }

    @Test
    void issuePendingItemDoesNotAdvanceOrRank() throws Exception {
        when(store.session(9, 3, true)).thenReturn(session("ACTIVE", 0, 0));
        when(store.pending(3, true)).thenReturn(item("ISSUED"));
        var command = parse(ISSUE, 3, 0, "new", "{}");
        var result = service.execute(store, LEARNER, command);
        assertThat(result.resource()).isEqualTo(5);
        assertThat(result.data()).isInstanceOfSatisfying(PracticeViews.Issued.class,
                issued -> assertThat(mapper.valueToTree(issued).toString()).doesNotContain("correctAnswer", "private explanation"));
        verify(store).save(eq(9L), eq(command), any(), eq(result), eq(NOW));
        verify(store, never()).advance(any(), anyString(), anyInt(), any(), any());
        verifyNoInteractions(provider);
    }

    @Test
    void issueExhaustedClosesSessionAndBindsSuccessToSession() throws Exception {
        var active = session("ACTIVE", 0, 0);
        when(store.session(9, 3, true)).thenReturn(active);
        when(store.candidates(9, 3, "SMART", scope)).thenReturn(List.of());
        when(store.session(9, 3, false)).thenReturn(session("EXHAUSTED", 0, 1));
        var command = parse(ISSUE, 3, 0, "key", "{}");
        var result = service.execute(store, LEARNER, command);
        assertThat(result.resource()).isEqualTo(3);
        assertThat(result.data()).isInstanceOfSatisfying(PracticeViews.Exhausted.class,
                view -> assertThat(view.session().status()).isEqualTo("EXHAUSTED"));
        verify(store).advance(active, "EXHAUSTED", 0, "CANDIDATE_EXHAUSTED", NOW);
        verifyNoInteractions(provider);
    }

    @Test
    void issueWithEligibleQuestionAndAbsentProviderFailsWithoutWriting() throws Exception {
        var active = session("ACTIVE", 0, 0);
        when(store.session(9, 3, true)).thenReturn(active);
        when(store.candidates(9, 3, "SMART", scope)).thenReturn(List.of(candidate()));
        assertFailure(() -> service.execute(store, LEARNER, parse(ISSUE, 3, 0, "key", "{}")), "NUMERICAL_FAILURE");
        verify(store, never()).save(anyLong(), any(), any(), any(), any());
        verify(store, never()).advance(any(), anyString(), anyInt(), any(), any());
    }

    @Test
    void plannedIssueLocksQuestionAndPersistsCompleteSnapshots() throws Exception {
        var active = session("ACTIVE", 0, 0);
        when(store.session(9, 3, true)).thenReturn(active);
        when(store.candidates(9, 3, "SMART", scope)).thenReturn(List.of(candidate()));
        when(provider.getIfAvailable()).thenReturn(policy);
        when(policy.planIssue(any())).thenReturn(new PracticeRecommendation.IssuePlan(4, 1, context(NOW), recommendation()));
        var prior = item("ISSUED");
        var q = new PracticeStore.Question(1, 2, "DS01", "SINGLE", "question", prior.visible().path("options"),
                prior.grading().path("correctAnswer"), "private explanation", "EASY");
        when(store.lockQuestion(4)).thenReturn(q);
        when(store.nextSequence(3)).thenReturn(1);
        when(store.issue(eq(3L), eq(4L), eq(q), eq(1), any(), any(), eq(context(NOW)), eq(recommendation()), eq(NOW)))
                .thenReturn(5L);
        when(store.item(3, 5, false)).thenReturn(prior);
        var result = service.execute(store, LEARNER, parse(ISSUE, 3, 0, "new", "{}"));
        assertThat(result.resource()).isEqualTo(5);
        var order = inOrder(store);
        order.verify(store).lockQuestion(4);
        order.verify(store).issue(eq(3L), eq(4L), eq(q), eq(1), any(), any(), eq(context(NOW)), eq(recommendation()), eq(NOW));
        order.verify(store).advance(active, "ACTIVE", 0, null, null);
    }

    @Test
    void invalidSnapshotCannotTrain() throws Exception {
        var base = item("ISSUED");
        var damaged = new PracticeStore.Item(base.id(), base.session(), base.question(), base.chapter(), base.revision(),
                base.sequence(), base.status(), base.issued(), base.visible(), base.grading(), base.context(),
                mapper.createObjectNode().put("schemaVersion", 1));
        when(store.session(9, 3, true)).thenReturn(session("ACTIVE", 0, 0));
        when(store.item(3, 5, true)).thenReturn(damaged);
        assertFailure(() -> service.execute(store, LEARNER, parse(SUBMIT, 3, 5, "key", "{\"selectedKeys\":[\"A\"]}")),
                "NUMERICAL_FAILURE");
        verifyNoInteractions(provider);
        verify(store, never()).save(anyLong(), any(), any(), any(), any());
    }

    @Test
    void oversizedSnapshotSchemaVersionFailsBeforeTraining() throws Exception {
        var base = item("ISSUED");
        var oversized = (com.fasterxml.jackson.databind.node.ObjectNode) base.context().deepCopy();
        oversized.put("schemaVersion", 4294967297L);
        var item = new PracticeStore.Item(base.id(), base.session(), base.question(), base.chapter(), base.revision(),
                base.sequence(), base.status(), base.issued(), base.visible(), base.grading(), oversized,
                base.recommendation());
        when(store.session(9, 3, true)).thenReturn(session("ACTIVE", 0, 0));
        when(store.item(3, 5, true)).thenReturn(item);
        assertFailure(() -> service.execute(store, LEARNER, parse(SUBMIT, 3, 5, "invalid", "{\"selectedKeys\":[\"A\"]}")),
                "INTERNAL_ERROR");
        verifyNoInteractions(provider);
        verify(store, never()).save(anyLong(), any(), any(), any(), any());
    }

    @Test
    void validWrongAnswerPersistsAttemptAndModelThenCompletes() throws Exception {
        var active = session("ACTIVE", 0, 12);
        var item = item("ISSUED");
        when(store.session(9, 3, true)).thenReturn(active);
        when(store.item(3, 5, true)).thenReturn(item);
        when(provider.getIfAvailable()).thenReturn(policy);
        JsonNode vector = mapper.readTree("[0,0,0,0,0,0,0]");
        JsonNode matrix = mapper.readTree("[[2,0,0,0,0,0,0],[0,1,0,0,0,0,0],[0,0,1,0,0,0,0],"
                + "[0,0,0,1,0,0,0],[0,0,0,0,1,0,0],[0,0,0,0,0,1,0],[0,0,0,0,0,0,1]]");
        var delta = new ModelDelta(0, 1, "f1", "p1", matrix, vector, 0.5, 0, "r1");
        when(policy.planUpdate(isNull(), any(), eq(false))).thenReturn(delta);
        when(store.answer(item, List.of("B"), false, delta, "1", NOW)).thenReturn(7L);
        var command = parse(SUBMIT, 3, 5, "key", "{\"selectedKeys\":[\"B\"]}");
        var result = service.execute(store, LEARNER, command);
        assertThat(result.data()).isInstanceOfSatisfying(PracticeViews.Feedback.class, view -> {
            assertThat(view.isCorrect()).isFalse();
            assertThat(view.correctKeys()).containsExactly("A");
            assertThat(view.progress().status()).isEqualTo("COMPLETED");
        });
        var order = inOrder(store);
        order.verify(store).model(9, 2, true);
        order.verify(store).answer(item, List.of("B"), false, delta, "1", NOW);
        order.verify(store).saveModel(9, 2, null, delta, NOW);
        order.verify(store).resolve(item, "ANSWERED", NOW);
        order.verify(store).advance(active, "COMPLETED", 1, "TARGET_REACHED", NOW);
        order.verify(store).save(eq(9L), eq(command), any(), eq(result), eq(NOW));
    }

    @Test
    void productionBeanIssuesAndTrainsThroughPracticeServiceAndReplayDoesNotTrainAgain() throws Exception {
        try (var context = new AnnotationConfigApplicationContext("app.quiz.recommendation")) {
            assertThat(context.getBeansOfType(PracticeRecommendation.class)).containsOnlyKeys("linUcbRecommendation");
            var production = new PracticeService(null, mapper, Clock.fixed(NOW, ZoneOffset.UTC),
                    context.getBeanProvider(PracticeRecommendation.class));
            var active = session("ACTIVE", 0, 0);
            when(store.session(9, 3, true)).thenReturn(active);
            when(store.candidates(9, 3, "SMART", scope)).thenReturn(List.of(candidate()));
            var prior = item("ISSUED");
            var question = new PracticeStore.Question(1, 2, "DS01", "SINGLE", "question", prior.visible().path("options"),
                    prior.grading().path("correctAnswer"), "private explanation", "EASY");
            when(store.lockQuestion(4)).thenReturn(question);
            when(store.nextSequence(3)).thenReturn(1);
            var inserted = new java.util.concurrent.atomic.AtomicReference<PracticeStore.Item>();
            when(store.issue(eq(3L), eq(4L), eq(question), eq(1), any(), any(), any(), any(), eq(NOW))).thenAnswer(call -> {
                inserted.set(new PracticeStore.Item(5, 3, 4, 2, 1, 1, "ISSUED", NOW, call.getArgument(4),
                        call.getArgument(5), call.getArgument(6), call.getArgument(7)));
                return 5L;
            });
            when(store.item(3, 5, false)).thenAnswer(call -> inserted.get());
            var issued = production.execute(store, LEARNER, parse(ISSUE, 3, 0, "issue", "{}"));
            assertThat(mapper.valueToTree(issued.data()).toString()).doesNotContain("private explanation", "eligibleArms");
            var issuedItem = inserted.get();
            assertThat(issuedItem.recommendation().path("eligibleArms").size()).isEqualTo(1);
            assertThat(issuedItem.recommendation().path("eligibleArms").get(0).path("score").doubleValue()).isEqualTo(1.5);

            when(store.item(3, 5, true)).thenReturn(issuedItem);
            when(store.answer(eq(issuedItem), eq(List.of("B")), eq(false), any(), eq("1"), eq(NOW))).thenReturn(7L);
            var submit = parse(SUBMIT, 3, 5, "submit", "{\"selectedKeys\":[\"B\"]}");
            var result = production.execute(store, LEARNER, submit);
            assertThat(result.data()).isInstanceOfSatisfying(PracticeViews.Feedback.class, feedback -> {
                assertThat(feedback.isCorrect()).isFalse();
                assertThat(feedback.progress().status()).isEqualTo("COMPLETED");
            });
            var delta = org.mockito.ArgumentCaptor.forClass(ModelDelta.class);
            verify(store).saveModel(eq(9L), eq(2L), isNull(), delta.capture(), eq(NOW));
            assertThat(delta.getValue().afterVersion()).isEqualTo(1);
            assertThat(delta.getValue().challenge()).isCloseTo(.575, within(1e-12));
            assertThat(delta.getValue().reward()).isZero();
            assertThat(delta.getValue().matrix().get(0).get(0).doubleValue()).isEqualTo(2);
            delta.getValue().vector().forEach(value -> assertThat(value.doubleValue()).isZero());

            when(store.session(9, 3, true)).thenReturn(session("COMPLETED", 1, 2));
            when(store.item(3, 5, true)).thenReturn(new PracticeStore.Item(5, 3, 4, 2, 1, 1, "ANSWERED", NOW,
                    issuedItem.visible(), issuedItem.grading(), issuedItem.context(), issuedItem.recommendation()));
            when(store.attemptId(5)).thenReturn(7L);
            when(store.saved(9, submit)).thenReturn(new PracticeStore.Saved(submit.fingerprint(false), "1", 200,
                    mapper.valueToTree(result.data()), 5));
            assertThat(production.execute(store, LEARNER, submit)).isEqualTo(result);
            verify(store, times(1)).saveModel(eq(9L), eq(2L), isNull(), any(), eq(NOW));
            verify(store, times(1)).answer(eq(issuedItem), eq(List.of("B")), eq(false), any(), eq("1"), eq(NOW));
        }
    }

    @Test
    void recommendationNumericalFailureReturns503WithoutIssueWrite() throws Exception {
        when(store.session(9, 3, true)).thenReturn(session("ACTIVE", 0, 0));
        when(store.candidates(9, 3, "SMART", scope)).thenReturn(List.of(candidate()));
        when(provider.getIfAvailable()).thenReturn(policy);
        when(policy.planIssue(any())).thenThrow(new PracticeRecommendation.NumericalFailure("invalid matrix"));
        assertThatThrownBy(() -> service.execute(store, LEARNER, parse(ISSUE, 3, 0, "numerical", "{}")))
                .isInstanceOfSatisfying(PracticeFailure.class, failure -> {
                    assertThat(failure.status).isEqualTo(503);
                    assertThat(failure.code).isEqualTo("NUMERICAL_FAILURE");
                });
        verify(store, never()).lockQuestion(anyLong());
        verify(store, never()).save(anyLong(), any(), any(), any(), any());
    }

    @Test
    void failureInIdempotencyWriteAfterBusinessUpdateRollsBackInsteadOfCommitting() throws Exception {
        var session = session("ACTIVE", 0, 0);
        var issued = item("ISSUED");
        var command = parse(END, 3, 0, "key", "{}");
        when(store.session(9, 3, true)).thenReturn(session);
        when(store.pending(3, true)).thenReturn(issued);
        when(store.session(9, 3, false)).thenReturn(session("FINISHED", 0, 1));
        doThrow(new SQLException("injected", "HY000", 1048)).when(store)
                .save(eq(9L), eq(command), any(), any(), eq(NOW));
        var connection = mock(java.sql.Connection.class);
        var tx = new PracticeTransactions(() -> connection, () -> 0L, () -> 0, millis -> {
            throw new AssertionError("write failure was retried");
        });
        assertFailure(() -> tx.run(PracticeTransactions.REQUEST_NANOS, false,
                (ignored, budget) -> service.execute(store, LEARNER, command)), "INTERNAL_ERROR");
        var order = inOrder(store, connection);
        order.verify(store).resolve(issued, "CANCELLED", NOW);
        order.verify(store).advance(session, "FINISHED", 0, "USER_REQUEST", NOW);
        order.verify(store).save(eq(9L), eq(command), any(), any(), eq(NOW));
        order.verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void invalidAnswerAndTerminalItemRespectPriorityAndDoNotWrite() throws Exception {
        var command = parse(SUBMIT, 3, 5, "key", "{\"selectedKeys\":[\"Z\"]}");
        when(store.session(9, 3, true)).thenReturn(session("FINISHED", 0, 1), session("ACTIVE", 0, 0));
        when(store.item(3, 5, true)).thenReturn(item("ISSUED"));
        assertFailure(() -> service.execute(store, LEARNER, command), "SESSION_TERMINAL");
        assertFailure(() -> service.execute(store, LEARNER, command), "INVALID_ANSWER");
        verifyNoInteractions(provider);
        verify(store, never()).save(anyLong(), any(), any(), any(), any());
    }

    @Test
    void skipAndEndUseExistingItemsAndKeepFeedbackNull() throws Exception {
        var active = session("ACTIVE", 0, 0);
        when(store.session(9, 3, true)).thenReturn(active);
        when(store.item(3, 5, true)).thenReturn(item("ISSUED"));
        when(store.session(9, 3, false)).thenReturn(session("ACTIVE", 0, 1), session("FINISHED", 0, 1));
        var skipped = service.execute(store, LEARNER, parse(SKIP, 3, 5, "skip", "{}"));
        assertThat(skipped.data()).isInstanceOfSatisfying(PracticeViews.Session.class,
                s -> assertThat(s.lastFeedback()).isNull());
        verify(store).resolve(item("ISSUED"), "SKIPPED", NOW);
        when(store.pending(3, true)).thenReturn(item("ISSUED"));
        var ended = service.execute(store, LEARNER, parse(END, 3, 0, "end", "{}"));
        assertThat(ended.data()).isInstanceOfSatisfying(PracticeViews.Session.class,
                s -> assertThat(s.status()).isEqualTo("FINISHED"));
        verify(store).resolve(item("ISSUED"), "CANCELLED", NOW);
        verifyNoInteractions(provider);
    }

    @Test
    void sameKeyReplaysBeforeTerminalStateAndDifferentPayloadConflicts() throws Exception {
        when(store.session(9, 3, true)).thenReturn(session("COMPLETED", 1, 2));
        when(store.item(3, 5, true)).thenReturn(item("ANSWERED"));
        when(store.attemptId(5)).thenReturn(7L);
        var command = parse(SUBMIT, 3, 5, "key", "{\"selectedKeys\":[\"A\"]}");
        var changed = parse(SUBMIT, 3, 5, "key", "{\"selectedKeys\":[\"B\"]}");
        var body = mapper.valueToTree(new PracticeViews.Feedback("5", "7", List.of("A"), true, List.of("A"),
                "private explanation", NOW.toString(), new PracticeViews.Progress("3", "COMPLETED", 1, 1)));
        var saved = new PracticeStore.Saved(command.fingerprint(false), "1", 200, body, 5);
        when(store.saved(eq(9L), any())).thenReturn(saved);
        assertThat(service.execute(store, LEARNER, command).data()).isInstanceOf(PracticeViews.Feedback.class);
        assertFailure(() -> service.execute(store, LEARNER, changed), "IDEMPOTENCY_CONFLICT");
        verify(store, never()).save(anyLong(), any(), any(), any(), any());
    }

    @Test
    void matchingSubmitRecordCannotExposeFeedbackBeforeAnswered() throws Exception {
        var command = parse(SUBMIT, 3, 5, "key", "{\"selectedKeys\":[\"A\"]}");
        when(store.session(9, 3, true)).thenReturn(session("ACTIVE", 0, 0));
        when(store.item(3, 5, true)).thenReturn(item("ISSUED"));
        when(store.saved(9, command)).thenReturn(new PracticeStore.Saved(command.fingerprint(false), "1", 200,
                mapper.createObjectNode().put("explanation", "private"), 5));
        assertFailure(() -> service.execute(store, LEARNER, command), "RESOURCE_NOT_FOUND");
        verify(store, never()).attemptId(anyLong());
        verifyNoInteractions(provider);
    }

    @Test
    void unauthorizedPathIsRejectedBeforeReadingHistory() throws Exception {
        var command = parse(ISSUE, 3, 0, "key", "{}");
        assertFailure(() -> service.execute(store, LEARNER, command), "RESOURCE_NOT_FOUND");
        verify(store, never()).saved(anyLong(), any());
    }

    @Test
    void unresolvedUserLockLeavesOutcomeUnknownForSameKeyRecovery() throws Exception {
        when(store.account(9, true)).thenThrow(new SQLException("lock timeout", "HY000", 1205));
        assertFailure(() -> service.execute(store, LEARNER, parse(END, 3, 0, "key", "{}")), "COMMAND_OUTCOME_UNKNOWN");
        verify(store, never()).saved(anyLong(), any());
    }

    @Test
    void communicationFailureKeepsItsSqlCauseAndSkipsRollbackAcrossTheTransactionBoundary() throws Exception {
        var connection = mock(java.sql.Connection.class);
        var link = new SQLException("communications link failure", "08S01", 2013);
        when(store.account(9, true)).thenThrow(link);
        var tx = new PracticeTransactions(() -> connection, () -> 0L, () -> 0, millis -> {
            throw new AssertionError("communication failure was retried");
        });

        var error = catchThrowable(() -> tx.run(PracticeTransactions.REQUEST_NANOS, false,
                (ignored, budget) -> service.execute(store, LEARNER, parse(END, 3, 0, "key", "{}"))));

        assertThat(error).isInstanceOfSatisfying(PracticeFailure.class, failure -> {
            assertThat(failure.code).isEqualTo("COMMAND_OUTCOME_UNKNOWN");
            assertThat(failure).hasCause(link);
            assertThat(link.getSQLState()).isEqualTo("08S01");
            assertThat(link.getErrorCode()).isEqualTo(2013);
        });
        verify(connection, never()).rollback();
        verify(connection).close();
        verify(connection, never()).commit();
    }

    @Test
    void nonCommunicationLockTimeoutKeepsItsCauseAndStillRollsBack() throws Exception {
        var connection = mock(java.sql.Connection.class);
        var lockTimeout = new SQLException("lock timeout", "HY000", 1205);
        when(store.account(9, true)).thenThrow(lockTimeout);
        var tx = new PracticeTransactions(() -> connection, () -> 0L, () -> 0, millis -> {
            throw new AssertionError("lock timeout was retried");
        });

        var error = catchThrowable(() -> tx.run(PracticeTransactions.REQUEST_NANOS, false,
                (ignored, budget) -> service.execute(store, LEARNER, parse(END, 3, 0, "key", "{}"))));

        assertThat(error).isInstanceOfSatisfying(PracticeFailure.class, failure -> {
            assertThat(failure.code).isEqualTo("COMMAND_OUTCOME_UNKNOWN");
            assertThat(failure).hasCause(lockTimeout);
        });
        verify(connection).rollback();
        verify(connection).close();
        verify(connection, never()).commit();
    }

    private static Candidate candidate() {
        return new Candidate(4, "q", 2, "DS01", "SINGLE", "EASY", 1, 0, null);
    }

    private PracticeStore.Session session(String status, int completed, long version) {
        return new PracticeStore.Session(3, "SMART", scope, status, 1, completed, version,
                NOW.minusSeconds(10), status.equals("ACTIVE") ? null : NOW);
    }

    private PracticeStore.Item item(String status) throws Exception {
        var visible = mapper.readTree("{\"schemaVersion\":1,\"type\":\"SINGLE\",\"stem\":\"question\","
                + "\"options\":[{\"key\":\"A\",\"text\":\"A\"},{\"key\":\"B\",\"text\":\"B\"}],"
                + "\"chapterCode\":\"DS01\",\"difficulty\":\"EASY\"}");
        var grading = mapper.readTree("{\"schemaVersion\":1,\"sourceRevision\":1,\"correctAnswer\":[\"A\"],"
                + "\"scoringVersion\":\"1\",\"explanation\":\"private explanation\"}");
        Instant issued = NOW.minusSeconds(5);
        return new PracticeStore.Item(5, 3, 4, 2, 1, 1, status, issued, visible, grading,
                context(issued), recommendation());
    }

    private JsonNode context(Instant asOf) {
        var context = mapper.createObjectNode().put("schemaVersion", 1).put("qBefore", .5)
                .put("asOf", asOf.toString()).put("featureVersion", "f1");
        context.putArray("x").add(1).add(.5).add(.5).add(.5).add(0).add(.5).add(.5);
        context.putObject("parameters").put("recent_global_window", 20).put("recent_arm_window", 5)
                .put("prior_mu", .5).put("prior_kappa", 4).put("count_scale", 10)
                .put("elapsed_days_scale", 3).put("unseen_arm_elapsed_feature", .5);
        return context;
    }

    private JsonNode recommendation() {
        var details = mapper.createObjectNode().put("schemaVersion", 1).put("mode", "SMART").put("chosenChapter", "DS01")
                .put("actualDifficulty", "EASY").put("targetDifficulty", "MEDIUM").put("policyVersion", "p1").put("modelVersion", 0);
        details.putArray("eligibleArms").addObject().put("chapterCode", "DS01").put("score", 1.5)
                .put("modelVersion", 0).put("smartIssueCount", 0).set("x", context(NOW).path("x"));
        details.putObject("questionOrderEvidence").put("questionCode", "q").put("actualDifficulty", "EASY")
                .put("issuedCount", 0).putNull("lastIssuedAt");
        return details;
    }

    private static byte[] aryEq(byte[] value) {
        return org.mockito.AdditionalMatchers.aryEq(value);
    }

    private static void assertFailure(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(PracticeFailure.class, f -> assertThat(f.code).isEqualTo(code));
    }
}
