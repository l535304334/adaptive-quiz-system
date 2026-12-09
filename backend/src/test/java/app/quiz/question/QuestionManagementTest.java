package app.quiz.question;

import app.quiz.auth.Actor;
import app.quiz.auth.Role;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QuestionManagementTest {
    private static final Actor ADMIN = new Actor(8, "test_admin", Role.ADMIN, true);
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final String QUESTION = """
            {"code":"P06_01","chapterId":"1","type":"TRUE_FALSE","difficulty":"MEDIUM","stem":"示例。",
             "options":[{"key":"true","text":"对"},{"key":"false","text":"错"}],
             "answerKeys":false,"explanation":"示例解析。","sourceRef":"fixture","reviewRef":null,"reviewStatus":"DRAFT"}
            """;

    @Test
    void parsesFalseExactlyAndRejectsUnknownFieldsOrMissingOptions() throws Exception {
        var parsed = QuestionInput.from(JSON.readTree(QUESTION), false);
        assertTrue(parsed.answerKeys().isBoolean());
        assertFalse(parsed.answerKeys().booleanValue());
        assertEquals(QuestionFailure.Kind.BAD_REQUEST, assertThrows(QuestionFailure.class,
                () -> QuestionInput.from(JSON.readTree(QUESTION.replace("\"code\"", "\"ownerId\"")), false)).kind);
        assertEquals(QuestionFailure.Kind.INVALID_QUESTION, assertThrows(QuestionFailure.class,
                () -> QuestionInput.from(JSON.readTree(QUESTION.replace("\"false\",\"text\"", "\"true\",\"text\"")), false)).kind);
    }

    @Test
    void reviewMustBindCodeTargetRevisionChapterAndContent() throws Exception {
        var question = QuestionInput.from(JSON.readTree(QUESTION.replace("null,\"reviewStatus\":\"DRAFT\"",
                "\"stem-v2\",\"reviewStatus\":\"APPROVED\"")), false);
        var reviewed = JSON.readTree("""
                {"format":"validated-demo-v1","questions":[
                  {"code":"P06_01","chapterCode":"DS01","revision":2,"type":"TRUE_FALSE","difficulty":"MEDIUM","stem":"示例。",
                   "options":[{"key":"true","text":"对"},{"key":"false","text":"错"}],"answer":false,"explanation":"示例解析。",
                   "sourceRef":"fixture","reviewStatus":"APPROVED","reviewRef":"stem-v2"}
                ]}""");
        var reviews = ReviewCatalog.parse(reviewed);
        reviews.requireExact(question, "DS01", 2);
        assertThrows(QuestionFailure.class, () -> reviews.requireExact(question, "DS01", 1));
        assertThrows(QuestionFailure.class, () -> reviews.requireExact(question, "DS02", 2));
        var revised = QUESTION.replace("null,\"reviewStatus\":\"DRAFT\"", "\"stem-v2\",\"reviewStatus\":\"APPROVED\"")
                .replace("\"answerKeys\":false", "\"answerKeys\":true");
        assertThrows(QuestionFailure.class, () ->
                reviews.requireExact(QuestionInput.from(JSON.readTree(revised), false), "DS01", 2));
        assertThrows(QuestionFailure.class, () -> ReviewCatalog.empty().requireExact(question, "DS01", 2));
    }

    @Test
    void learnerCannotInvokeAnyManagementReadOrWriteButCanReadPublicChapters() throws Exception {
        QuestionRepository repository = mock(QuestionRepository.class);
        var controller = new QuestionController(repository);
        Actor learner = new Actor(9, "test_learner", Role.LEARNER, true);
        assertEquals(QuestionFailure.Kind.FORBIDDEN, assertThrows(QuestionFailure.class,
                () -> controller.detail(learner, "1")).kind);
        assertEquals(QuestionFailure.Kind.FORBIDDEN, assertThrows(QuestionFailure.class,
                () -> controller.add(learner, request(QUESTION))).kind);
        verifyNoInteractions(repository);
        when(repository.chapters()).thenReturn(List.of(new QuestionRepository.ChapterView("1", "DS01", "绪论")));
        var result = controller.chapters(learner);
        var chapter = JSON.valueToTree(result.getBody()).path("data").get(0);
        assertEquals(3, chapter.size());
        assertEquals("DS01", chapter.path("code").asText());
        assertFalse(chapter.has("answerKeys"));
    }

    @Test
    void strictRequestFailureOccursBeforeAnyRepositoryOperation() throws IOException {
        QuestionRepository repository = mock(QuestionRepository.class);
        var controller = new QuestionController(repository);
        assertEquals(QuestionFailure.Kind.BAD_REQUEST, assertThrows(QuestionFailure.class,
                () -> controller.add(ADMIN, request(QUESTION.replace("\"code\":\"P06_01\"", "\"code\":\"x\",\"code\":\"y\"")))).kind);
        assertEquals(QuestionFailure.Kind.BAD_REQUEST, assertThrows(QuestionFailure.class,
                () -> controller.add(ADMIN, request(QUESTION + " ".repeat(65_536)))).kind);
        var excessivePage = new MockHttpServletRequest();
        excessivePage.setParameter("pageSize", "101");
        assertEquals(QuestionFailure.Kind.BAD_REQUEST, assertThrows(QuestionFailure.class,
                () -> controller.list(ADMIN, excessivePage)).kind);
        verifyNoInteractions(repository);
    }

    @Test
    void writeResponsesKeepFullPrivateDtoAndDisableUsesRevision() throws Exception {
        QuestionRepository repository = mock(QuestionRepository.class);
        var controller = new QuestionController(repository);
        var input = QuestionInput.from(JSON.readTree(QUESTION), false);
        var now = Instant.parse("2026-01-01T00:00:00Z");
        when(repository.create(input)).thenReturn(new QuestionRepository.AdminQuestionView("2", "P06_01", "1",
                "TRUE_FALSE", "MEDIUM", "示例。", input.options(), input.answerKeys(), "示例解析。", "fixture",
                null, "DRAFT", 1, now, now));
        var created = controller.add(ADMIN, request(QUESTION));
        assertEquals(201, created.getStatusCode().value());
        assertEquals("no-store", created.getHeaders().getCacheControl());
        var view = JSON.valueToTree(created.getBody()).path("data");
        assertEquals(15, view.size());
        assertTrue(view.path("answerKeys").isBoolean());

        when(repository.disable(2L, 1)).thenReturn(new QuestionRepository.DisableView("2", 2, "DISABLED"));
        assertEquals("DISABLED", JSON.valueToTree(controller.disable(ADMIN, "2", request("{\"expectedRevision\":1}"))
                .getBody()).path("data").path("status").asText());
        verify(repository).disable(2L, 1);
    }

    private static MockHttpServletRequest request(String body) {
        var request = new MockHttpServletRequest();
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }
}
