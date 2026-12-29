package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.rules.support.Secrets;
import ru.akvine.zond.rules.support.privacy.InlineCredentials.Match;
import ru.akvine.zond.rules.support.privacy.InlineCredentials.Type;

import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Неструктурированные фрагменты: текст сообщения, содержимое запроса, комментарий, аргументы команды. */
public final class InlineAssignments {
    private static final Pattern PAIR = Pattern.compile(
            "(?iu)(?<![\\p{L}\\d_.-])([\\p{L}][\\p{L}\\d_.-]{0,127}+)([\"']?)\\h{0,16}([:=])\\h{0,16}");
    private static final Pattern TAG = Pattern.compile(
            "(?iu)<(?:[\\w-]{1,48}:)?([\\p{L}][\\p{L}\\d_.-]{0,80})\\h*>([^<>\\r\\n]{1,4096})</(?:[\\w-]{1,48}:)?\\1\\h*>");
    private static final Pattern ARGUMENT = Pattern.compile(
            "(?iu)(?<!\\S)(?:--|-D)([\\p{L}][\\p{L}\\d._-]{0,126})(?:=|\\h{1,16})");
    private static final Pattern CURL_USER = Pattern.compile(
            "(?i)(?<!\\S)(?:--(?:proxy-)?user|-u)(?:=|\\h{1,16})[\"']?[^:\\s\"']{0,128}:");
    private static final Pattern COOKIE = Pattern.compile("(?i)\\b(?:set-)?cookie\\h{0,8}:");
    private static final Set<String> SESSION = Set.of("session", "sessionid", "jsessionid", "sid", "phpsessid",
            "rememberme", "sessiontoken", "connectsid", "authsessionid", "csrftoken", "xsrftoken");
    private static final Pattern FUNCTION = Pattern.compile("^[a-zA-Z_$][a-zA-Z_\\d.$]{0,80}\\(");
    private static final Set<String> LABELS = Set.of("пароль", "токен", "секрет", "ключдоступа", "пинкод",
            "xapikey", "xauthtoken", "xsubscriptionkey", "xaccesskey");
    private static final Set<String> DESCRIPTIONS = Set.of("input", "string", "string!", "token", "sample",
            "failed", "error", "passwd", "missing", "required", "expired", "invalid", "empty", "wrong", "string?",
            "secret", "unknown", "masked", "hidden", "redacted", "disabled", "enabled", "optional", "encrypted",
            "valid", "updated", "changed", "expires", "none", "present", "absent", "null", "true", "false",
            "требуется", "обязателен", "неверный", "скрыто", "пароль");
    private static final int MAX_LENGTH = 4096;

    private InlineAssignments() {
    }

    public static void scan(String input, Consumer<Match> matches) {
        if (input.length() < 5) {
            return;
        }
        if (input.indexOf('=') >= 0 || input.indexOf(':') >= 0) {
            ScriptAssignments.inspect(input, matches);
        }
        if (input.contains("</")) {
            Matcher tag = TAG.matcher(input);
            while (tag.find()) {
                if (secret(tag.group(1)) && fits(tag.group(1), tag.group(2).strip(), true)) {
                    matches.accept(new Match(Type.ASSIGNMENT, tag.start(2), tag.end(2)));
                }
            }
        }
        if (input.contains("--") || input.contains("-D") || input.contains("-u")) {
            command(input, matches);
        }
    }

    public static void pairs(String input, Consumer<Match> matches) {
        Matcher pair = PAIR.matcher(input);
        boolean cookie = false;
        while (pair.find()) {
            String name = pair.group(1);
            if (pair.start() > 0 && "?&;".indexOf(input.charAt(pair.start() - 1)) >= 0 && !cookie) {
                continue;
            }
            String compact = CredentialValues.compact(name);
            if (compact.equals("cookie") || compact.equals("setcookie")) {
                cookie = true;
                continue;
            }
            boolean session = SESSION.contains(compact) && (cookie || COOKIE.matcher(input).find());
            if (!session && !secret(name)) {
                continue;
            }
            Token value = token(input, pair.end());
            if (value == null) {
                continue;
            }
            boolean structured = !pair.group(2).isEmpty() || value.quoted() || pair.group(3).equals("=") || session;
            String content = value.content(input);
            if (!value.quoted() && FUNCTION.matcher(content).find()) {
                continue;
            }
            if (fits(name, content, structured) && (!session || content.length() >= 8)) {
                Type type = session ? Type.COOKIE : Type.ASSIGNMENT;
                matches.accept(new Match(type, value.start(), value.end()));
            }
        }
    }

    public static boolean secret(String key) {
        return LABELS.contains(CredentialValues.compact(key)) || CredentialValues.secretKey(key);
    }

    public static void command(String input, Consumer<Match> matches) {
        Matcher args = ARGUMENT.matcher(input);
        while (args.find()) {
            String key = args.group(1);
            if (secret(key)) {
                emitCommand(input, args.end(), key, matches);
            }
        }
        if (input.contains("curl") || input.contains("CURL")) {
            Matcher user = CURL_USER.matcher(input);
            while (user.find()) {
                emitCommand(input, user.end(), "password", matches);
            }
        }
    }

    public static void emitCommand(String input, int offset, String key, Consumer<Match> matches) {
        Token value = token(input, offset);
        if (value == null) {
            return;
        }
        String argument = value.content(input);
        if (!argument.startsWith("-") && !FUNCTION.matcher(argument).find()
                && fits(key, CredentialValues.shell(argument), true)) {
            matches.accept(new Match(Type.COMMAND, value.start(), value.end()));
        }
    }

    public static boolean fits(String key, String content, boolean structured) {
        if (content.isEmpty() || content.length() > MAX_LENGTH || content.startsWith("{")
                || content.startsWith("%") || content.startsWith("?") || content.startsWith("[")
                || content.startsWith("#") || content.startsWith(":") || content.startsWith("<")
                || content.endsWith("(") || content.contains("()") || content.contains("://")
                || content.equalsIgnoreCase(key) && !Secrets.isWellKnownDefault(content)
                || ScriptAssignments.reference(content)
                || DESCRIPTIONS.contains(content.toLowerCase(Locale.ROOT))) {
            return false;
        }
        CredentialValues.Kind kind = CredentialValues.classify(key, content);
        if (kind == CredentialValues.Kind.ABSENT) {
            return false;
        }
        if (kind == CredentialValues.Kind.DEFAULT || kind == CredentialValues.Kind.FALLBACK) {
            return true;
        }
        if (content.length() < 3 || content.indexOf('(') >= 0 && content.endsWith(")")) {
            return false;
        }
        boolean digits = content.chars().anyMatch(Character::isDigit);
        boolean punctuation = content.chars().anyMatch(c -> "!@$^*~%&+/".indexOf(c) >= 0);
        return (digits || punctuation) && content.length() >= 4
                || structured && content.length() >= 6 && !Secrets.isNameLike(content)
                && !content.equals(content.toUpperCase(Locale.ROOT));
    }

    /** Извлекает границы без копирования всей строки и учитывает экранированные кавычки. */
    public static Token token(String input, int offset) {
        if (offset >= input.length()) {
            return null;
        }
        char first = input.charAt(offset);
        boolean quoted = first == '"' || first == '\'';
        int start = quoted ? offset + 1 : offset;
        int index = start;
        while (index < input.length() && index - start <= MAX_LENGTH) {
            char next = input.charAt(index);
            if (next == '\n' || next == '\r' || quoted && next == first
                    || !quoted && (Character.isWhitespace(next) || "\"';&,]})<>".indexOf(next) >= 0)) {
                break;
            }
            if (next == '\\' && index + 1 < input.length()) {
                index++;
            }
            index++;
        }
        if (index == start || index - start > MAX_LENGTH || quoted
                && (index == input.length() || input.charAt(index) != first)) {
            return null;
        }
        return new Token(start, index, quoted);
    }

    public record Token(int start, int end, boolean quoted) {
        public String content(String input) {
            return input.substring(start, end);
        }
    }
}
