package ru.akvine.zond.rules.support.privacy;

import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Отправляет только тип и границы совпадения. Значения не сохраняются в индексе. */
public final class InlineCredentials {
    public enum Type {
        USER_INFO("пароль в адресе подключения"),
        PARAMETER("учётные данные в параметре адреса или строке подключения"),
        HEADER("готовое значение заголовка авторизации"),
        ASSIGNMENT("значение секретного параметра в тексте"),
        COOKIE("идентификатор сессии в заголовке Cookie"),
        COMMAND("учётные данные в аргументах команды"),
        TOKEN("строка характерного формата токена доступа"),
        PRIVATE_KEY("блок закрытого ключа");

        private final String label;

        private Type(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public record Match(Type type, int start, int end) {
    }

    private static final Pattern USER_INFO = Pattern.compile(
            "://([^\\s/?:@#\"'<>]{1,256}):([^\\s/?#@\"'<>]{1,1024})@(?=[\\p{L}\\d\\[])");
    private static final Pattern ORACLE = Pattern.compile(
            "(?i)jdbc:oracle:(?:thin|oci\\d*):[^\\s/@:]{1,128}/([^\\s@\"']{1,1024})@(?=\\S)");
    private static final Pattern PARAMETER = Pattern.compile(
            "(?i)(?:[?&;]|&amp;)([a-z][a-z0-9._-]{0,80})=([^\\s&#;\"'<>]{1,4096})");
    private static final Pattern HEADER = Pattern.compile(
            "(?i)\\b(?:basic|bearer)\\h+([a-z0-9_.~+/=-]{8,4096})(?![a-z0-9_.~+/=-])");
    private static final Pattern TOKEN = Pattern.compile(
            "(?<![\\w-])(?:gh[pousr]_[A-Za-z0-9]{36,255}|github_pat_[A-Za-z0-9_]{64,255}|"
                    + "glpat-[A-Za-z0-9_-]{20,255}|xox[baprs]-[A-Za-z0-9-]{20,255}|"
                    + "[sr]k_live_[A-Za-z0-9]{20,255}|AIza[\\w-]{35}|"
                    + "eyJ[A-Za-z0-9_-]{10,2048}\\.eyJ[A-Za-z0-9_-]{6,4096}\\.[A-Za-z0-9_-]{16,2048})"
                    + "(?![\\w-])");
    private static final Pattern PRIVATE = Pattern.compile(
            "-----BEGIN ((?:RSA |DSA |EC |OPENSSH |ENCRYPTED |PGP )?PRIVATE KEY(?: BLOCK)?)-----");
    private static final Pattern PLACEHOLDER = Pattern.compile(
            "(?i)^(?:placeholder|example|redacted|dummy|my[_-]?token|your[_-]?.+|access[_-]?token|"
                    + "client[_-]?secret|password|token|sample|undefined|xxxxxxxx+|<.*>)$");

    private InlineCredentials() {
    }

    public static void scan(String value, Consumer<Match> matches) {
        formats(value, matches);
        InlineAssignments.scan(value, matches);
    }

    public static void formats(String value, Consumer<Match> matches) {
        if (value.length() < 5) {
            return;
        }
        if (value.contains("://") && value.indexOf('@') >= 0) {
            Matcher uri = USER_INFO.matcher(value);
            while (uri.find()) {
                String password = uri.group(2);
                if (password.equalsIgnoreCase("password") || material("password", password)) {
                    matches.accept(new Match(Type.USER_INFO, uri.start(2), uri.end(2)));
                }
            }
        }
        if (value.indexOf('@') >= 0 && value.indexOf('/') >= 0 && value.indexOf(':') >= 0) {
            Matcher oracle = ORACLE.matcher(value);
            while (oracle.find()) {
                if (material("password", oracle.group(1))) {
                    matches.accept(new Match(Type.USER_INFO, oracle.start(1), oracle.end(1)));
                }
            }
        }
        if (value.indexOf('=') >= 0 && (value.indexOf('?') >= 0 || value.indexOf('&') >= 0 || value.indexOf(';') >= 0)) {
            Matcher parameter = PARAMETER.matcher(value);
            while (parameter.find()) {
                String key = parameter.group(1);
                if (CredentialValues.secretKey(key) && material(key, parameter.group(2))) {
                    matches.accept(new Match(Type.PARAMETER, parameter.start(2), parameter.end(2)));
                }
            }
        }
        if (value.indexOf(' ') >= 0 || value.indexOf('\t') >= 0) {
            Matcher header = HEADER.matcher(value);
            while (header.find()) {
                String content = header.group(1);
                if (material("token", content) && looksEncoded(content)) {
                    matches.accept(new Match(Type.HEADER, header.start(1), header.end(1)));
                }
            }
        }
        if (value.length() > 19 && (value.indexOf('_') >= 0 || value.indexOf('-') >= 0
                || value.contains("eyJ") || value.contains("AIza"))) {
            Matcher token = TOKEN.matcher(value);
            while (token.find()) {
                String content = token.group();
                if (looksEncoded(content) && !content.contains("xxxxxxxx")) {
                    matches.accept(new Match(Type.TOKEN, token.start(), token.end()));
                }
            }
        }
        if (value.contains("-----BEGIN ")) {
            Matcher key = PRIVATE.matcher(value);
            while (key.find()) {
                String closing = "-----END " + key.group(1) + "-----";
                int end = value.indexOf(closing, key.end());
                if (end > key.end() + 40) {
                    matches.accept(new Match(Type.PRIVATE_KEY, key.start(), end + closing.length()));
                }
            }
        }
    }

    /** В примере Markdown явно сокращён первый сегмент JWT. Маскирование выполняется и для таких значений. */
    public static boolean clippedExample(String text, Match match) {
        if (match.type() != Type.HEADER || !text.startsWith("eyJ", match.start())
                || match.end() - match.start() < 11 || !text.startsWith("...", match.end() - 3)
                || text.indexOf('.', match.start()) != match.end() - 3) {
            return false;
        }
        // Рассматриваем ограниченный фрагмент, чтобы много заголовков в одном файле не требовали повторного
        // прохода по всему документу. Между двумя отдельными блоками заголовок остаётся значимым.
        int begin = Math.max(0, match.start() - 2048);
        for (int index = match.start() - 3; index >= begin; index--) {
            if (text.startsWith("```", index)) {
                return text.regionMatches(true, index, "```http", 0, 7)
                        && lineBreak(text, index + 7) && closingFence(text, match.end());
            }
        }
        return false;
    }

    public static boolean lineBreak(String text, int start) {
        return text.startsWith("\n", start) || text.startsWith("\r\n", start)
                || text.startsWith("\\n", start) || text.startsWith("\\r\\n", start);
    }

    public static boolean closingFence(String text, int start) {
        return text.startsWith("\n```", start) || text.startsWith("\r\n```", start)
                || text.startsWith("\\n```", start) || text.startsWith("\\r\\n```", start);
    }

    public static boolean material(String key, String value) {
        return !PLACEHOLDER.matcher(value).matches() && !value.startsWith("%s")
                && !value.startsWith(":") && !value.startsWith("{")
                && CredentialValues.classify(key, value) != CredentialValues.Kind.ABSENT;
    }

    public static boolean looksEncoded(String value) {
        boolean digit = false;
        boolean upper = false;
        boolean lower = false;
        boolean delimiter = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            digit |= Character.isDigit(c);
            upper |= Character.isUpperCase(c);
            lower |= Character.isLowerCase(c);
            delimiter |= c == '=' || c == '+' || c == '/';
        }
        return (upper || lower) && (digit || delimiter || upper && lower && value.length() >= 16);
    }
}
