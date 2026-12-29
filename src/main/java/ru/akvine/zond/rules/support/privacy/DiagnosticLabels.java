package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LogValues;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.PropertyAccess;
import ru.akvine.zond.rules.support.Secrets;
import ru.akvine.zond.rules.support.privacy.PersonalData.Category;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Origin;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Имя свойства, ключ чтения и подпись поля имеют разный вес. */
public final class DiagnosticLabels {
    private static final Pattern SECURITY_OBJECT = Pattern.compile(".*(AuthenticationToken|Authentication)$");
    // Типы, значение которых попадает в лог как есть
    private static final Set<String> TEXT_TYPES = Set.of(
            "String", "CharSequence", "StringBuilder", "StringBuffer", "char[]", "byte[]", "Object", "Serializable");
    private static final Pattern CONSTANT_NAME = Pattern.compile("^[A-Z][A-Z0-9_]*$");

    // Подпись перед значением кончается разделителем, а не словом: "password = [", "token: '"
    private static final Pattern LABEL_TAIL = Pattern.compile("[\\s=:\\[({'\"<>-]+$");
    private static final Pattern LABEL_WORDS = Pattern.compile("([\\p{L}0-9]+[\\s_-]+)*[\\p{L}0-9]+$");
    private static final Pattern WORD_BREAK = Pattern.compile("[\\s_-]+|(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");
    private static final int LABEL_LENGTH = 3;
    // Подписи, которые называют секрет однозначно. Слова token и credentials сюда не входят: токеном
    // называют и лексему разбора, и метку страницы, а по имени переменной их находит основная проверка
    private static final Set<String> LABEL_SECRETS = Set.of(
            "password", "passwd", "pwd", "passphrase", "secret", "cvv", "apikey");
    private static final Set<String> LABEL_PAIRS = Set.of(
            "api key", "private key", "secret key", "access key", "card number", "pin code");

    // Имена, которые ничего не говорят о значении: что это за значение, сообщает подпись в шаблоне. Имя со своим
    // смыслом (actionName, userId) подписи не уступает: "tried to check otp {}" с getActionName() - не код
    private static final Set<String> GENERIC_NAMES = Set.of(
            "value", "val", "v", "code", "data", "text", "str", "string", "s", "arg", "argument", "param",
            "parameter", "input", "result", "res", "body", "content", "payload", "it", "x", "tmp", "temp", "obj",
            "object", "o", "raw");

    // Одноразовый код подтверждения: otp, verificationCode, "authentication code = [{}]"
    private static final Set<String> ONE_TIME_WORDS = Set.of("otp", "totp");
    private static final String CODE = "code";
    private static final Set<String> CODE_PURPOSES = Set.of(
            "authentication", "authorization", "auth", "verification", "verify", "confirmation", "confirm", "sms",
            "otp", "totp",
            "mfa", "tfa", "security", "recovery", "restore", "reset", "registration", "activation", "login",
            "signin");
    // Класс, который сам занят одноразовыми кодами: в нем переменная code - это и есть код
    private static final Pattern ONE_TIME_CLASS = Pattern.compile(
            ".*(TwoFactor|Otp|OTP|OneTime|Mfa|MFA|Verification).*");
    // Числом одноразовый код бывает так же часто, как строкой
    private static final Set<String> NUMBER_TYPES = Set.of("int", "long", "Integer", "Long");
    private static final Set<String> METRICS = Set.of("boolean", "Boolean", "void", "Class", "OptionalInt");
    private static final Set<String> AUTHORIZATION = Set.of("authorization", "proxyauthorization",
            "authheader", "authheadervalue", "authorizationheader", "authorizationheadervalue",
            "authorizationvalue", "proxyauthorizationheader", "bearertoken", "bearerheader", "bearerauthorization");
    private static final Set<String> AUTH_HEADERS = Set.of("xapikey",
            "xauthtoken", "xcsrftoken", "xsessiontoken", "xaccesstoken", "sessionid", "jsessionid", "setcookie");
    private static final Set<String> EXPLICIT_SECRET_LABELS = Set.of("access token", "refresh token", "auth token",
            "client secret", "bearer token", "session id", "authorization", "пароль", "паролем", "токен");
    private static final Set<String> CODE_NAMES = Set.of("onetimepassword", "onetimecode", "otpcode",
            "smscode", "twofactorcode", "mfacode", "totpcode");
    private static final Pattern NON_VALUE = Pattern.compile(
            "(?i)^(?:is|has|hasValid|validate|send|verify|update|createNew|check|isValid|set|save|delete|reset|change)"
                    + "(?:user|account|valid|new)?(?:email|phone|otp|password|token|secret|iban|ssn)$");

    private DiagnosticLabels() {
    }

    public static String name(Expression value) {
        if (value.isNameExpr()) {
            return value.asNameExpr().getNameAsString();
        }
        if (value.isTypeExpr() && value.getParentNode().orElse(null) instanceof MethodReferenceExpr reference) {
            return MethodReferences.receiverName(reference);
        }
        if (value.isFieldAccessExpr()) {
            return value.asFieldAccessExpr().getNameAsString();
        }
        if (value instanceof MethodCallExpr call && call.getArguments().isEmpty()) {
            return PropertyAccess.readProperty(call).orElse(call.getNameAsString());
        }
        return "";
    }

    public static PrivateValue byName(Expression value) {
        String name = name(value);
        if (name.isBlank() || CONSTANT_NAME.matcher(name).matches() || NON_VALUE.matcher(name).matches()) {
            return PrivateValue.UNKNOWN;
        }
        PrivateValue result = key(name, Origin.NAME);
        if (!result.disclosed() && name.equalsIgnoreCase(CODE) && otpContext(value)) {
            result = PrivateValue.otp(Origin.NAME);
        }
        if (!result.disclosed()) {
            return result;
        }
        String type = LocalTypes.typeOf(value).orElse("");
        if (METRICS.contains(type) || SECURITY_OBJECT.matcher(type).matches()
                || !type.isEmpty() && LogValues.plainEnum(value, type)) {
            return PrivateValue.SAFE;
        }
        if (type.isEmpty() || TEXT_TYPES.contains(type) || NUMBER_TYPES.contains(type)
                || PersonalData.named(name) == Category.BIRTH_DATE && (type.equals("LocalDate") || type.equals("Date"))) {
            return result;
        }
        if (result.secret() != null) {
            return PrivateValue.credential(Origin.NAME, Confidence.SUSPICION);
        }
        return PrivateValue.UNKNOWN;
    }

    public static boolean otpContext(Node value) {
        return value.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(type -> ONE_TIME_CLASS.matcher(type.getNameAsString()).matches()).isPresent();
    }

    public static PrivateValue key(String name, Origin origin) {
        if (name.isBlank() || name.length() > 256 || Secrets.isProtectedName(name)) {
            return PrivateValue.UNKNOWN;
        }
        String compact = CredentialValues.compact(name).replace(" ", "");
        if (CODE_NAMES.contains(compact) || isOneTimeName(words(name))) {
            return PrivateValue.otp(origin);
        }
        Category category = PersonalData.named(name);
        if (category != null) {
            return PrivateValue.data(category, origin, Confidence.PROBABLE);
        }
        if (AUTHORIZATION.contains(compact)) {
            return PrivateValue.authorization(origin);
        }
        if (CredentialValues.secretKey(name) || AUTH_HEADERS.contains(compact) || compact.equals("пароль")) {
            return PrivateValue.credential(origin, Confidence.PROBABLE);
        }
        return PrivateValue.UNKNOWN;
    }

    public static PrivateValue label(String prefix, Expression value) {
        if (prefix.isBlank() || !GENERIC_NAMES.contains(name(value).toLowerCase(Locale.ROOT))) {
            return PrivateValue.UNKNOWN;
        }
        String text = prefix.substring(Math.max(prefix.length() - 96, 0));
        List<String> label = words(text);
        if (label.isEmpty() || Secrets.isProtectedName(String.join("_", label))) {
            return PrivateValue.UNKNOWN;
        }
        String type = LocalTypes.typeOf(value).orElse("");
        if (!type.isEmpty() && !TEXT_TYPES.contains(type) && !NUMBER_TYPES.contains(type)) {
            return PrivateValue.UNKNOWN;
        }
        if (isOneTimeName(label)) {
            return PrivateValue.otp(Origin.LABEL);
        }
        String tail = String.join(" ", label.subList(Math.max(0, label.size() - 2), label.size()));
        if (AUTHORIZATION.contains(tail.replace(" ", "")) || AUTHORIZATION.contains(label.getLast())) {
            return PrivateValue.authorization(Origin.LABEL);
        }
        if (isSecretLabel(label) || EXPLICIT_SECRET_LABELS.contains(tail)
                || EXPLICIT_SECRET_LABELS.contains(label.getLast())) {
            return PrivateValue.credential(Origin.LABEL, Confidence.PROBABLE);
        }
        Category category = PersonalData.named(tail);
        return category == null ? PrivateValue.UNKNOWN
                : PrivateValue.data(category, Origin.LABEL, Confidence.PROBABLE);
    }

    // Последние слова подписи в нижнем регистре: "Send authentication code = [" -> send, authentication, code
    public static List<String> words(String label) {
        Matcher tail = LABEL_WORDS.matcher(LABEL_TAIL.matcher(label).replaceAll(""));
        if (!tail.find()) {
            return List.of();
        }
        List<String> words = Arrays.stream(WORD_BREAK.split(tail.group()))
                .filter(word -> !word.isEmpty())
                .map(word -> word.toLowerCase(Locale.ROOT))
                .toList();
        return words.subList(Math.max(0, words.size() - LABEL_LENGTH), words.size());
    }

    // "password = {}", "api key: {}"; "encrypted password = {}" и "password length = {}" секрета не называют
    public static boolean isSecretLabel(List<String> label) {
        if (label.isEmpty() || Secrets.isProtectedName(String.join("_", label))) {
            return false;
        }
        String last = label.get(label.size() - 1);
        return LABEL_SECRETS.contains(last)
                || label.size() > 1 && LABEL_PAIRS.contains(label.get(label.size() - 2) + " " + last);
    }

    // otp, userOtp, verificationCode, "sms code"; errorCode и "status code" сюда не попадают
    public static boolean isOneTimeName(List<String> words) {
        if (words.isEmpty()) {
            return false;
        }
        String last = words.get(words.size() - 1);
        return ONE_TIME_WORDS.contains(last)
                || CODE.equals(last) && words.size() > 1 && CODE_PURPOSES.contains(words.get(words.size() - 2));
    }
}
