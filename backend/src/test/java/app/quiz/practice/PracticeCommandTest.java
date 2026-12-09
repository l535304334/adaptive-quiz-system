package app.quiz.practice;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PracticeCommandTest {
    @Test
    void fingerprintMatchesCanonicalBytesAndIgnoresEscapingAndWhitespace() throws Exception {
        var command = parse(PracticeCommand.Type.SUBMIT, 4, 5, "Key",
                "{\"selectedKeys\":[\"B\",\"\\u0041\",\"\\n\",\"界\"]}");
        String canonical = "{\"canonicalVersion\":1,\"commandType\":\"SUBMIT\","
                + "\"path\":\"/api/v1/practice/sessions/4/items/5/answers\","
                + "\"payload\":{\"selectedKeys\":[\"B\",\"A\",\"\\u000a\",\"界\"]}}";
        assertThat(command.fingerprint(false)).isEqualTo(MessageDigest.getInstance("SHA-256")
                .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        assertThat(command.fingerprint(false)).isEqualTo(parse(PracticeCommand.Type.SUBMIT, 4, 5, "other",
                " { \"selectedKeys\" : [\"B\", \"A\", \"\\u000a\", \"界\"] } ").fingerprint(false));
        assertThat(command.fingerprint(false)).isNotEqualTo(parse(PracticeCommand.Type.SUBMIT, 4, 6, "Key",
                "{\"selectedKeys\":[\"B\",\"A\",\"\\n\",\"界\"]}").fingerprint(false));
    }

    @Test
    void onlyMultipleIgnoresOptionOrderAndDuplicatesRemainInFingerprint() {
        var left = parse(PracticeCommand.Type.SUBMIT, 4, 5, "key", "{\"selectedKeys\":[\"B\",\"A\"]}");
        var right = parse(PracticeCommand.Type.SUBMIT, 4, 5, "key", "{\"selectedKeys\":[\"A\",\"B\"]}");
        var repeated = parse(PracticeCommand.Type.SUBMIT, 4, 5, "key", "{\"selectedKeys\":[\"A\",\"B\",\"B\"]}");
        assertThat(left.fingerprint(true)).isEqualTo(right.fingerprint(true)).isNotEqualTo(repeated.fingerprint(true));
        assertThat(left.fingerprint(false)).isNotEqualTo(right.fingerprint(false));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"mode\":\"SMART\",\"scope\":{},\"targetCount\":-0}",
            "{\"mode\":\"SMART\",\"scope\":{},\"targetCount\":1e0}",
            "{\"mode\":\"SMART\",\"scope\":{},\"targetCount\":1.0}",
            "{\"mode\":\"SMART\",\"scope\":{},\"targetCount\":1,\"targetCount\":1}",
            "{\"mode\":\"SMART\",\"scope\":{},\"targetCount\":1,\"userId\":7}",
            "{\"mode\":\"\\ud800\",\"scope\":{},\"targetCount\":1}",
            "{\"mode\":\"SMART\",\"scope\":{},\"targetCount\":121}",
            "{\"mode\":\"SMART\",\"scope\":{},\"targetCount\":1} {}"
    })
    void rejectsMalformedStart(String body) {
        assertThatThrownBy(() -> parse(PracticeCommand.Type.START, 0, 0, "key", body))
                .isInstanceOfSatisfying(PracticeFailure.class, failure -> assertThat(failure.code).isEqualTo("INVALID_REQUEST"));
    }

    @Test
    void rejectsMissingKeyAndNonCanonicalId() {
        assertThatThrownBy(() -> parse(PracticeCommand.Type.ISSUE, 1, 0, null, "{}"))
                .isInstanceOfSatisfying(PracticeFailure.class,
                        failure -> assertThat(failure.code).isEqualTo("IDEMPOTENCY_KEY_REQUIRED"));
        for (String invalid : new String[]{"0", "01", "-1", "9223372036854775808"}) {
            assertThatThrownBy(() -> PracticeCommand.id(invalid)).isInstanceOf(PracticeFailure.class);
        }
        assertThat(PracticeCommand.id("9223372036854775807")).isEqualTo(Long.MAX_VALUE);
    }

    static PracticeCommand parse(PracticeCommand.Type type, long sid, long iid, String key, String body) {
        return PracticeCommand.parse(type, sid, iid, key, new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }
}
