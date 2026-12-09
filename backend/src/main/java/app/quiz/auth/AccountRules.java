package app.quiz.auth;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

final class AccountRules {
    private static final Pattern CODE = Pattern.compile("[a-z][a-z0-9_]{3,31}");

    private AccountRules() {
    }

    static boolean validCode(String value) {
        return value != null && CODE.matcher(value).matches();
    }

    static boolean validPassword(String value) {
        if (value == null || value.length() < 12 || value.length() > 128) {
            return false;
        }
        int length = value.codePointCount(0, value.length());
        return length >= 12 && length <= 64
                && value.codePoints().noneMatch(cp -> cp == 0 || (cp >= 0xd800 && cp <= 0xdfff))
                && value.getBytes(StandardCharsets.UTF_8).length <= 72;
    }
}
