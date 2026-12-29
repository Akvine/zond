package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.rules.support.privacy.PersonalData.Category;

import java.util.BitSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Последняя проверка фрагментов исходника до кодирования в HTML, JSON, Markdown и текст. */
public final class PrivateText {
    public static final String MASK = "[скрыто]";
    private static final Pattern ENTRY = Pattern.compile(
            "(?iu)(?<![\\p{L}\\d_.-])([\\p{L}][\\p{L}\\d_.-]{0,127})[\"']?\\h{0,16}[:=]\\h{0,16}");
    private static final Pattern NUMBER = Pattern.compile(
            "(?<![\\d.])(?:\\+\\d[ ()-]{0,3})?\\d(?:[ ()-]{0,3}\\d){8,18}(?!\\d)");
    private static final Pattern ACCOUNT = Pattern.compile("(?<![A-Z0-9])[A-Z]{2}\\d{2}[A-Z0-9]{11,30}(?![A-Z0-9])");
    private static final Pattern SCHEME = Pattern.compile("(?i)\\b(?:basic|bearer)\\h+([a-z0-9+_/~=.\\-]{5,})");
    private static final Set<String> SPECIAL = Set.of("authorization", "proxyauthorization", "cookie", "setcookie",
            "xapikey", "otp", "onetimecode", "sessionid", "пароль", "токен", "pin", "пин");
    private final String raw;
    private BitSet hidden;

    public PrivateText(String raw) {
        this.raw = raw;
    }

    public static String mask(String raw) {
        return new PrivateText(raw).scan().result();
    }

    public PrivateText scan() {
        if (raw.isEmpty()) {
            return this;
        }
        PersonalData.addresses(raw, address -> hide(address.start(), address.end()));
        InlineCredentials.scan(raw, item -> hide(item.start(), item.end()));
        if (raw.indexOf('=') >= 0 || raw.indexOf(':') >= 0) {
            assignments();
        }
        if (raw.indexOf('B') >= 0 || raw.indexOf('b') >= 0) {
            Matcher auth = SCHEME.matcher(raw);
            while (auth.find()) {
                hide(auth.start(1), auth.end(1));
            }
        }
        if (raw.length() >= 9 && raw.chars().filter(Character::isDigit).limit(9).count() == 9) {
            numbers();
        }
        return this;
    }

    public void assignments() {
        Matcher item = ENTRY.matcher(raw);
        while (item.find()) {
            int start = item.end();
            if (start >= raw.length()) {
                break;
            }
            String key = item.group(1);
            String leaf = key.substring(key.lastIndexOf('.') + 1);
            boolean cookie = leaf.equalsIgnoreCase("cookie") || leaf.equalsIgnoreCase("set-cookie");
            if (!CredentialValues.secretKey(key) && PersonalData.named(key) == null
                    && !SPECIAL.contains(CredentialValues.compact(leaf))) {
                continue;
            }
            char first = raw.charAt(start);
            if (first == '"' || first == '\'') {
                hide(start + 1, quotedEnd(start + 1, first));
                continue;
            }
            int end = start;
            while (end < raw.length()) {
                char next = raw.charAt(end);
                if (next == '\n' || next == '\r' || next == '"' || next == '\'' || next == '<'
                        || !cookie && ("&;,)}]".indexOf(next) >= 0 || Character.isWhitespace(next))) {
                    break;
                }
                end++;
            }
            hide(start, end);
        }
    }

    public int quotedEnd(int start, char quote) {
        for (int i = start; i < raw.length(); i++) {
            char current = raw.charAt(i);
            if (current == quote) {
                return i;
            }
            if (current == '\\') {
                i++;
            }
        }
        return raw.length();
    }

    public void numbers() {
        Matcher number = NUMBER.matcher(raw);
        while (number.find()) {
            String value = number.group();
            if (value.startsWith("+") || PersonalData.literal(Category.CARD, value)
                    || PersonalData.literal(Category.TAX_ID, value) || PersonalData.literal(Category.PENSION_ID, value)
                    || value.matches("\\d{3}-\\d{2}-\\d{4}")) {
                hide(number.start(), number.end());
            }
        }
        Matcher account = ACCOUNT.matcher(raw);
        while (account.find()) {
            if (PersonalData.literal(Category.ACCOUNT, account.group())) {
                hide(account.start(), account.end());
            }
        }
    }

    public void hide(int start, int end) {
        if (end > start) {
            if (hidden == null) {
                hidden = new BitSet();
            }
            hidden.set(start, end);
        }
    }

    public String result() {
        if (hidden == null) {
            return raw;
        }
        StringBuilder safe = new StringBuilder();
        int from = 0;
        for (int start = hidden.nextSetBit(0); start >= 0; start = hidden.nextSetBit(from)) {
            safe.append(raw, from, start).append(MASK);
            from = hidden.nextClearBit(start);
        }
        return safe.append(raw, from, raw.length()).toString();
    }
}
