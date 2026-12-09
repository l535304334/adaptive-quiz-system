package app.quiz.question;

import app.quiz.shared.CourseDatabaseTarget;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Pattern;

import static app.quiz.question.DemoSeedImport.required;

/** Explicit import entry for a separately approved formal course schema. */
public final class FormalSeedImport {
    private static final int MAX_TARGET_APPROVAL_BYTES = 16 * 1024;
    private static final Pattern URL = Pattern.compile("jdbc:mysql://127\\.0\\.0\\.1:"
            + CourseDatabaseTarget.PORT + "/(quiz_course_[a-z0-9_]{1,52})");

    private FormalSeedImport() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Provide the validated formal import payload path");
        var settings = System.getenv();
        var target = target(settings);
        var batch = DemoSeedImport.parse(Files.readAllBytes(Path.of(args[0])),
                required(settings, "QUIZ_FORMAL_SEED_PAYLOAD_SHA256"), true);
        var counts = DemoSeedImport.connectAndApply(target, batch, required(settings, "QUIZ_FORMAL_SEED_USER"),
                required(settings, "QUIZ_FORMAL_SEED_PASSWORD"), true);
        System.out.println("COMMITTED approved formal coverage: " + counts);
    }

    static DemoSeedImport.Target target(Map<String, String> settings) throws IOException, NoSuchAlgorithmException {
        if (!"true".equals(settings.get("QUIZ_FORMAL_SEED_WRITE_ALLOWED"))) {
            throw new IllegalStateException("Formal seed writes require separate explicit authorization");
        }
        String configuredUrl = required(settings, "QUIZ_FORMAL_SEED_DB_URL");
        var url = URL.matcher(configuredUrl);
        if (!url.matches() || CourseDatabaseTarget.SCHEMA.equals(url.group(1))
                || CourseDatabaseTarget.M2_SCHEMA.equals(url.group(1))) {
            throw new IllegalArgumentException("Expected a separately authorized formal course schema");
        }
        var approval = readTargetApproval(settings);
        if (!configuredUrl.equals(approvalField(approval, "jdbcUrl"))) {
            throw new IllegalArgumentException("Formal JDBC URL does not match the approved target");
        }
        var identity = new CourseDatabaseTarget(approvalField(approval, "serverUuid"));
        var directory = Path.of(approvalField(approval, "dataDirectory")).normalize();
        if (!directory.isAbsolute()) throw new IllegalArgumentException("Expected an absolute MySQL data directory");
        return new DemoSeedImport.Target(identity.uuid(), directory, approvalField(approval, "serverVersion"),
                approvalField(approval, "account"), url.group(1));
    }

    private static JsonNode readTargetApproval(Map<String, String> settings) throws IOException, NoSuchAlgorithmException {
        String location = required(settings, "QUIZ_FORMAL_SEED_TARGET_APPROVAL_FILE");
        String pinnedSha256 = required(settings, "QUIZ_FORMAL_SEED_TARGET_APPROVAL_SHA256");
        var path = Path.of(location);
        if (!path.isAbsolute() || location.startsWith("\\\\") || location.startsWith("//")
                || !pinnedSha256.matches("[a-fA-F0-9]{64}")) {
            throw new IllegalArgumentException("Formal target approval requires an absolute local path and SHA-256");
        }
        byte[] content;
        try (var stream = Files.newInputStream(path)) {
            content = stream.readNBytes(MAX_TARGET_APPROVAL_BYTES + 1);
        }
        String actualSha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        if (content.length > MAX_TARGET_APPROVAL_BYTES || !actualSha256.equalsIgnoreCase(pinnedSha256)) {
            throw new IllegalArgumentException("Formal target approval SHA-256 or size mismatch");
        }
        var approval = QuestionInput.JSON.readTree(content);
        if (approval == null || !approval.isObject() || approval.size() != 5) {
            throw new IllegalArgumentException("Expected a formal target approval with five identity fields");
        }
        return approval;
    }

    private static String approvalField(JsonNode approval, String name) {
        var value = approval.path(name);
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw new IllegalArgumentException("Formal target approval is missing " + name);
        }
        return value.textValue();
    }
}
