package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.rules.support.Secrets;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Отделяет встроенное значение от адреса хранилища, ссылки и метаданных настройки. */
public final class CredentialValues {
    public enum Kind {
        ABSENT, DEFAULT, LITERAL, FALLBACK
    }

    private static final Set<String> EMPTY = Set.of("", "null", "true", "false", "none", "undefined", "n/a");
    private static final Set<String> ACCESS_KEYS = Set.of(
            "password", "passphrase", "apikey", "clientsecret", "accesstoken", "refreshtoken", "authtoken", "bearertoken", "bottoken",
            "signingkey", "secretaccesskey", "serviceaccountkey", "webhooksecret", "accesssecret", "authkey",
            "encryptionkey", "jwtsecret", "hmacsecret", "sharedsecret", "subscriptionkey", "sasltoken",
            "xapikey", "personalaccesstoken", "xauthtoken", "appsecret", "secretkey", "saslpassword");
    private static final Pattern REFERENCE = Pattern.compile(
            "(?i)^(?:\\$[\\w.]+|\\$\\([\\w.:-]+\\)|%[\\w.-]+%|@[\\w.-]+@|"
                    + "(?:env|file|classpath|vault|configtree|secret|aws-secretsmanager|sm|ref|optional:file):.+|"
                    + "/(?:run|var/run)/secrets/.+|#\\{.*}|\\{\\{.*}}|<[^<>]+>)$", Pattern.DOTALL);
    private static final Pattern PROTECTED = Pattern.compile(
            "(?i)^(?:ENC\\(.*\\)|ENC\\[.*]|\\{[\\w-]*cipher}.*|"
                    + "\\{(?:bcrypt|argon2|pbkdf2|scrypt|sha256|ssha|ldap)}.*|\\$(?:2[aby]|argon2\\w*)\\$.*)$",
            Pattern.DOTALL);
    private static final Pattern AMOUNT = Pattern.compile(
            "(?i)^-?\\d+(?:\\.\\d+)?(?:ms|ns|us|s|m|h|d|kb|mb|gb)?$|^P(?:T)?[\\d.HMSD]+$");
    private static final Pattern NUMERIC_KEY = Pattern.compile("(?i)pass|pwd|pin|secret|credential|cvv|otp");
    private static final Pattern INDEX = Pattern.compile("\\[\\d+\\]$");
    private static final Pattern SHELL = Pattern.compile(
            "^\\$\\{([A-Za-z_][A-Za-z_0-9]*)(:?[-=+?])(.*)}$", Pattern.DOTALL);
    private static final int MAX_VALUE = 16_384;
    private static final int MAX_NESTING = 12;

    private CredentialValues() {
    }

    public static boolean secretKey(String key) {
        if (key.isBlank() || key.length() > 512) {
            return false;
        }
        String name = INDEX.matcher(key).replaceFirst("");
        String leaf = name.substring(name.lastIndexOf('.') + 1);
        String compact = compact(leaf);
        return ACCESS_KEYS.contains(compact) || Secrets.isSecretName(leaf)
                || name.endsWith(".key") && Secrets.isSecretName(name);
    }

    public static String compact(String key) {
        return key.replace("-", "").replace("_", "").replace(".", "").toLowerCase(Locale.ROOT);
    }

    public static Kind forSetting(String key, String raw) {
        return secretKey(key) ? classify(key, raw) : Kind.ABSENT;
    }

    /** Нормализация только для подстановок shell/Compose. У Spring после двоеточия свой синтаксис. */
    public static String shell(String raw) {
        String text = unquote(raw.strip());
        boolean fallback = false;
        for (int i = 0; i < MAX_NESTING && text.startsWith("${"); i++) {
            Matcher expansion = SHELL.matcher(text);
            if (!expansion.matches()) {
                return "";
            }
            String operator = expansion.group(2);
            if (operator.endsWith("?")) {
                return "";
            }
            fallback = true;
            text = unquote(expansion.group(3).strip());
        }
        return fallback ? "${ENV:" + text + "}" : text;
    }

    public static boolean deploymentSetting(String name, String raw) {
        if (!secretKey(name) || raw.isEmpty()) {
            return false;
        }
        String expanded = shell(raw);
        Kind kind = classify(name, expanded);
        return kind != Kind.ABSENT && (kind == Kind.FALLBACK || Secrets.isSecretValue(expanded));
    }

    public static Kind classify(String key, String raw) {
        if (raw == null || raw.length() > MAX_VALUE) {
            return Kind.ABSENT;
        }
        String text = unquote(raw.strip());
        boolean fallback = false;
        for (int depth = 0; text.startsWith("${"); depth++) {
            if (depth >= MAX_NESTING) {
                return Kind.ABSENT;
            }
            int split = separator(text);
            if (split < 0) {
                return Kind.ABSENT;
            }
            text = unquote(text.substring(split + 1, text.length() - 1).strip());
            fallback = true;
        }
        if (text.isBlank() || text.contains("${") || text.contains("{{") || text.startsWith("$(")
                || REFERENCE.matcher(text).matches() || PROTECTED.matcher(text).matches()
                || EMPTY.contains(text.toLowerCase(Locale.ROOT))
                || Secrets.isStub(text) || text.chars().noneMatch(Character::isLetterOrDigit)
                || AMOUNT.matcher(text).matches()
                && !NUMERIC_KEY.matcher(key.substring(key.lastIndexOf('.') + 1)).find()) {
            return Kind.ABSENT;
        }
        if (Secrets.isWellKnownDefault(text)) {
            return Kind.DEFAULT;
        }
        return fallback ? Kind.FALLBACK : Kind.LITERAL;
    }

    /** Двоеточие относится к текущей подстановке. Запасной пароль сам может содержать двоеточие. */
    public static int separator(String text) {
        if (!text.startsWith("${") || !text.endsWith("}")) {
            return -1;
        }
        int depth = 0;
        int split = -1;
        for (int i = 2; i < text.length() - 1; i++) {
            char next = text.charAt(i);
            if (next == '\\') {
                i++;
            } else if (next == '{') {
                depth++;
            } else if (next == '}') {
                if (--depth < 0) {
                    return -1;
                }
            } else if (next == ':' && depth == 0 && split < 0) {
                split = i;
            }
        }
        return depth == 0 && split > 2 ? split : -1;
    }

    public static String unquote(String value) {
        if (value.length() >= 2 && value.charAt(0) == value.charAt(value.length() - 1)
                && (value.charAt(0) == '"' || value.charAt(0) == '\'')) {
            return value.substring(1, value.length() - 1).strip();
        }
        return value;
    }
}
