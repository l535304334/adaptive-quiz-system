package app.quiz.question;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

import static app.quiz.question.QuestionFailure.Kind.INVALID_QUESTION;

/** Immutable allowlist from a hash-pinned, independently reviewed local seed export. */
record ReviewCatalog(Map<String, JsonNode> reviewedByReference) {
    static ReviewCatalog configured(Environment environment) {
        String location = environment.getProperty("QUIZ_QUESTION_REVIEW_EXPORT");
        String sha256 = environment.getProperty("QUIZ_QUESTION_REVIEW_SHA256");
        if (location == null && sha256 == null) return empty();
        if (location == null || sha256 == null || !sha256.matches("[a-fA-F0-9]{64}")
                || !Path.of(location).isAbsolute() || location.startsWith("\\\\") || location.startsWith("//")) {
            throw new IllegalStateException("Question review export requires an absolute local file and its SHA-256");
        }
        try (var stream = Files.newInputStream(Path.of(location))) {
            int maxSize = 9 * 1024 * 1024;
            byte[] content = stream.readNBytes(maxSize + 1);
            String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
            if (content.length > maxSize || !actual.equalsIgnoreCase(sha256)) {
                throw new IllegalStateException("Question review export size or SHA-256 differs");
            }
            return parse(QuestionInput.JSON.readTree(content));
        } catch (IOException | NoSuchAlgorithmException invalid) {
            throw new IllegalStateException("Question review export could not be verified");
        }
    }

    static ReviewCatalog empty() {
        return new ReviewCatalog(Map.of());
    }

    static ReviewCatalog parse(JsonNode doc) {
        if (doc == null || !doc.isObject() || doc.size() != 2
                || !Set.of("validated-demo-v1", "validated-formal-v1").contains(doc.path("format").asText())
                || !doc.path("questions").isArray() || doc.path("questions").isEmpty()) {
            throw new IllegalStateException("Invalid reviewed question export");
        }
        Map<String, JsonNode> reviews = new HashMap<>();
        Set<String> versions = new HashSet<>();
        for (JsonNode question : doc.get("questions")) {
            QuestionInput input = validateRow(question);
            if (!versions.add(input.code() + ":" + question.get("revision").intValue())
                    || reviews.putIfAbsent(input.reviewRef(), question.deepCopy()) != null) {
                throw new IllegalStateException("Invalid or duplicate reviewed question version");
            }
        }
        return new ReviewCatalog(Map.copyOf(reviews));
    }

    private static QuestionInput validateRow(JsonNode question) {
        JsonNode chapter = question.path("chapterCode");
        JsonNode revision = question.path("revision");
        if (!question.isObject() || question.size() != 12 || !question.has("answer")
                || !chapter.isTextual() || !chapter.textValue().matches("DS0[1-8]") || !revision.isIntegralNumber()
                || !revision.canConvertToInt() || revision.intValue() < 1) {
            throw new IllegalStateException("Question review export has an invalid chapter or revision");
        }
        var shape = (ObjectNode) question.deepCopy();
        shape.remove("chapterCode");
        shape.remove("revision");
        shape.put("chapterId", "1");
        shape.set("answerKeys", shape.remove("answer"));
        try {
            QuestionInput input = QuestionInput.from(shape, false);
            if (!"APPROVED".equals(input.reviewStatus()) || input.reviewRef() == null) throw INVALID_QUESTION.reject();
            return input;
        } catch (QuestionFailure invalid) {
            throw new IllegalStateException("Question review export contains an invalid row");
        }
    }

    void requireExact(QuestionInput input, String chapterCode, int targetRevision) {
        if (!"APPROVED".equals(input.reviewStatus())) return;
        JsonNode reviewed = input.reviewRef() == null ? null : reviewedByReference.get(input.reviewRef());
        if (reviewed == null
                || !input.code().equals(reviewed.path("code").asText()) || reviewed.path("revision").intValue() != targetRevision
                || !chapterCode.equals(reviewed.path("chapterCode").asText())
                || !input.type().equals(reviewed.path("type").asText()) || !input.difficulty().equals(reviewed.path("difficulty").asText())
                || !input.stem().equals(reviewed.path("stem").asText()) || !input.explanation().equals(reviewed.path("explanation").asText())
                || !input.sourceRef().equals(reviewed.path("sourceRef").asText())
                || !input.answerKeys().equals(reviewed.path("answer"))
                || !QuestionInput.JSON.valueToTree(input.options()).equals(reviewed.path("options"))) {
            throw INVALID_QUESTION.reject();
        }
    }
}
