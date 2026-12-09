package app.quiz.practice;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

record PracticeCommand(Type type, long session, long item, String key, ObjectNode payload) {
    enum Type { START, ISSUE, SUBMIT, SKIP, END }

    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build());

    static PracticeCommand parse(Type type, long sid, long iid, String key, InputStream input) {
        if (key == null) {
            throw new PracticeFailure(400, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key is required");
        }
        if (!key.matches("[A-Za-z0-9_-]{1,64}")) {
            throw PracticeFailure.invalid();
        }
        try {
            byte[] raw = input.readNBytes(MAX_BODY_BYTES + 1);
            if (raw.length > MAX_BODY_BYTES) {
                throw PracticeFailure.invalid();
            }
            String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw)).toString();
            try (var parser = JSON.createParser(text)) {
                while (parser.nextToken() != null) {
                    if (parser.currentToken() == JsonToken.VALUE_NUMBER_FLOAT
                            || parser.currentToken() == JsonToken.VALUE_NUMBER_INT && "-0".equals(parser.getText())) {
                        throw PracticeFailure.invalid();
                    }
                }
            }
            JsonNode parsed;
            try (var parser = JSON.createParser(text)) {
                parsed = JSON.readTree(parser);
                if (!(parsed instanceof ObjectNode) || parser.nextToken() != null) {
                    throw PracticeFailure.invalid();
                }
            }
            ObjectNode payload = (ObjectNode) parsed;
            validate(type, payload);
            // Canonicalization validates all string code points before acquiring the user lock.
            canonical(payload, new StringBuilder());
            return new PracticeCommand(type, sid, iid, key, payload);
        } catch (IOException malformed) {
            throw PracticeFailure.invalid();
        }
    }

    static long id(String raw) {
        if (!raw.matches("[1-9][0-9]{0,18}")) {
            throw PracticeFailure.invalid();
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException malformed) {
            throw PracticeFailure.invalid();
        }
    }

    private static void validate(Type type, ObjectNode p) {
        if (type == Type.START) {
            if (p.size() != 3 || !p.path("mode").isTextual() || !p.path("scope").isObject()
                    || !p.path("targetCount").isIntegralNumber() || !p.path("targetCount").canConvertToInt()
                    || p.path("targetCount").intValue() < 1 || p.path("targetCount").intValue() > 120) {
                throw PracticeFailure.invalid();
            }
            JsonNode scope = p.get("scope");
            if ("SPECIAL".equals(p.path("mode").textValue())) {
                if (scope.size() != 2 || !scope.path("chapterCode").isTextual() || !scope.path("difficulty").isTextual()) {
                    throw PracticeFailure.invalid();
                }
            } else if (!scope.isEmpty()) {
                throw PracticeFailure.invalid();
            }
        } else if (type == Type.SUBMIT) {
            if (p.size() != 1 || !p.path("answer").isBoolean() && !p.path("selectedKeys").isArray()) {
                throw PracticeFailure.invalid();
            }
            for (JsonNode key : p.path("selectedKeys")) {
                if (!key.isTextual()) {
                    throw PracticeFailure.invalid();
                }
            }
        } else if (!p.isEmpty()) {
            throw PracticeFailure.invalid();
        }
    }

    byte[] fingerprint(boolean multiple) {
        ObjectNode body = payload;
        if (multiple && payload.path("selectedKeys").isArray()) {
            body = payload.deepCopy();
            List<String> keys = new ArrayList<>();
            payload.path("selectedKeys").forEach(node -> keys.add(node.textValue()));
            Collections.sort(keys);
            var sorted = body.putArray("selectedKeys");
            keys.forEach(sorted::add);
        }
        ObjectNode object = JSON.createObjectNode().put("canonicalVersion", 1)
                .put("commandType", type.name()).put("path", path());
        object.set("payload", body);
        StringBuilder bytes = new StringBuilder();
        canonical(object, bytes);
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes.toString().getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private String path() {
        String base = "/api/v1/practice/sessions";
        return switch (type) {
            case START -> base;
            case ISSUE -> base + "/" + session + "/items";
            case SUBMIT -> base + "/" + session + "/items/" + item + "/answers";
            case SKIP -> base + "/" + session + "/items/" + item + "/skip";
            case END -> base + "/" + session + "/end";
        };
    }

    private static void canonical(JsonNode node, StringBuilder out) {
        if (node.isObject()) {
            var names = new ArrayList<String>();
            node.fieldNames().forEachRemaining(names::add);
            Collections.sort(names);
            out.append('{');
            for (int i = 0; i < names.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                String name = names.get(i);
                string(name, out);
                out.append(':');
                canonical(node.get(name), out);
            }
            out.append('}');
        } else if (node.isArray()) {
            out.append('[');
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                canonical(node.get(i), out);
            }
            out.append(']');
        } else if (node.isTextual()) {
            string(node.textValue(), out);
        } else if (node.isIntegralNumber() || node.isBoolean()) {
            out.append(node.asText());
        } else {
            throw PracticeFailure.invalid();
        }
    }

    private static void string(String text, StringBuilder out) {
        out.append('"');
        for (int offset = 0; offset < text.length();) {
            int cp = text.codePointAt(offset);
            offset += Character.charCount(cp);
            if (cp >= 0xd800 && cp <= 0xdfff) {
                throw PracticeFailure.invalid();
            }
            if (cp <= 0x1f) {
                out.append("\\u00").append(Character.forDigit(cp >>> 4, 16)).append(Character.forDigit(cp & 15, 16));
            } else {
                if (cp == '"' || cp == '\\') {
                    out.append('\\');
                }
                out.appendCodePoint(cp);
            }
        }
        out.append('"');
    }
}
