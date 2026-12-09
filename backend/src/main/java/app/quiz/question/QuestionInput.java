package app.quiz.question;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static app.quiz.question.QuestionFailure.Kind.BAD_REQUEST;
import static app.quiz.question.QuestionFailure.Kind.INVALID_QUESTION;

record QuestionInput(String code, long chapterId, String type, String difficulty, String stem, List<Option> options,
                     JsonNode answerKeys, String explanation, String sourceRef, String reviewRef, String reviewStatus) {
    static final Set<String> STATUSES = Set.of("DRAFT", "APPROVED", "DISABLED");
    static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int MAX_BODY = 64 * 1024;
    private static final Set<String> FIELDS = Set.of("code", "chapterId", "type", "difficulty", "stem", "options",
            "answerKeys", "explanation", "sourceRef", "reviewRef", "reviewStatus");
    private static final Set<String> QUESTION_TYPES = Set.of("SINGLE", "MULTIPLE", "TRUE_FALSE");
    private static final Set<String> DIFFICULTIES = Set.of("EASY", "MEDIUM", "HARD");
    private static final Set<String> NON_TEXT_FIELDS = Set.of("options", "answerKeys", "reviewRef");

    record Option(String key, String text) {}

    static JsonNode body(HttpServletRequest request) {
        try {
            if (request.getContentType() == null
                    || !MediaType.APPLICATION_JSON.includes(MediaType.parseMediaType(request.getContentType()))) {
                throw BAD_REQUEST.reject();
            }
            var bytes = request.getInputStream().readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) throw BAD_REQUEST.reject();
            String decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return JSON.readTree(decoded);
        } catch (IOException | InvalidMediaTypeException invalid) {
            throw BAD_REQUEST.reject();
        }
    }

    static QuestionInput from(JsonNode body, boolean update) {
        if (body == null || !body.isObject() || body.size() != FIELDS.size() + (update ? 1 : 0)
                || FIELDS.stream().anyMatch(field -> !body.has(field)) || update && !body.has("expectedRevision")) {
            throw BAD_REQUEST.reject();
        }
        for (String field : FIELDS) {
            if (!NON_TEXT_FIELDS.contains(field) && !body.path(field).isTextual()) {
                throw BAD_REQUEST.reject();
            }
        }
        if (!body.path("options").isArray() || !body.path("answerKeys").isArray() && !body.path("answerKeys").isBoolean()
                || !body.path("reviewRef").isTextual() && !body.path("reviewRef").isNull()) {
            throw BAD_REQUEST.reject();
        }

        String code = body.get("code").textValue();
        long chapterId = id(body.get("chapterId").textValue());
        String type = body.get("type").textValue();
        String difficulty = body.get("difficulty").textValue();
        String reviewStatus = body.get("reviewStatus").textValue();
        if (!code.matches("[A-Za-z0-9_-]{1,64}") || !QUESTION_TYPES.contains(type)
                || !DIFFICULTIES.contains(difficulty) || !STATUSES.contains(reviewStatus)) {
            throw INVALID_QUESTION.reject();
        }

        List<Option> options = options(body.get("options"));
        var keys = new HashSet<String>();
        if (options.size() < 2 || options.stream().anyMatch(option -> !option.key().matches("[A-Za-z0-9_-]+")
                || !keys.add(option.key()))) {
            throw INVALID_QUESTION.reject();
        }
        JsonNode answer = body.get("answerKeys");
        validateAnswer(type, keys, answer);
        String reviewRef = body.get("reviewRef").isNull() ? null : text(body.get("reviewRef"), 255, false);
        return new QuestionInput(code, chapterId, type, difficulty, text(body.get("stem"), 65_535, true), options,
                answer.deepCopy(), text(body.get("explanation"), 65_535, true),
                text(body.get("sourceRef"), 255, false), reviewRef, reviewStatus);
    }

    static List<Option> options(JsonNode array) {
        if (!array.isArray()) throw BAD_REQUEST.reject();
        List<Option> values = new ArrayList<>();
        for (JsonNode option : array) {
            if (!option.isObject() || option.size() != 2 || !option.path("key").isTextual()
                    || !option.path("text").isTextual()) throw BAD_REQUEST.reject();
            values.add(new Option(text(option.get("key"), 65_535, true), text(option.get("text"), 65_535, true)));
        }
        return List.copyOf(values);
    }

    private static void validateAnswer(String type, Set<String> keys, JsonNode answer) {
        if (type.equals("TRUE_FALSE")) {
            if (!answer.isBoolean() || !keys.equals(Set.of("true", "false"))) throw INVALID_QUESTION.reject();
            return;
        }
        if (!answer.isArray() || answer.isEmpty() || type.equals("SINGLE") && answer.size() != 1) {
            throw INVALID_QUESTION.reject();
        }
        var seen = new HashSet<String>();
        for (JsonNode key : answer) {
            if (!key.isTextual()) throw BAD_REQUEST.reject();
            if (!keys.contains(key.textValue()) || !seen.add(key.textValue())) throw INVALID_QUESTION.reject();
        }
        long longest = type.equals("SINGLE") ? 21L + keys.stream().mapToInt(String::length).max().orElseThrow()
                : 18L + keys.stream().mapToLong(key -> key.length() + 3L).sum();
        if (longest > MAX_BODY) throw INVALID_QUESTION.reject();
    }

    private static String text(JsonNode value, int limit, boolean utf8) {
        String text = value.textValue();
        if (text.isBlank() || !StandardCharsets.UTF_8.newEncoder().canEncode(text)
                || (utf8 ? text.getBytes(StandardCharsets.UTF_8).length : text.codePointCount(0, text.length())) > limit) {
            throw INVALID_QUESTION.reject();
        }
        return text;
    }

    static long id(String raw) {
        if (raw == null || !raw.matches("[1-9][0-9]{0,18}")) throw BAD_REQUEST.reject();
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException invalid) {
            throw BAD_REQUEST.reject();
        }
    }

    static int expectedRevision(JsonNode body) {
        if (body == null || !body.isObject() || !body.path("expectedRevision").isIntegralNumber()
                || !body.path("expectedRevision").canConvertToInt() || body.path("expectedRevision").intValue() < 1) {
            throw BAD_REQUEST.reject();
        }
        return body.get("expectedRevision").intValue();
    }
}
