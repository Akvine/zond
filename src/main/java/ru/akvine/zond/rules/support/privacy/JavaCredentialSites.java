package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.text.StringElements;

import java.util.Optional;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Позиции пароля и токена в известных API. Для обычных пар ключ-значение проверяется именно ключ. */
public final class JavaCredentialSites {
    private static final Pattern WRITER = Pattern.compile(
            "(?i)(?:set|with)?(?:password|passwd|pwd|passphrase|secret|token|api_?key|private_?key"
                    + "|access_?key|credential|clientSecret|secretKey|accessToken|refreshToken|authToken"
                    + "|bearerToken|apiToken|signingKey|secretAccessKey|botToken|bearerAuth)");
    private static final Set<String> PAIRS = Set.of("put", "putIfAbsent", "setProperty", "addProperty",
            "set", "add", "header", "addHeader", "setHeader", "withHeader", "queryParam", "addQueryParameter",
            "addDataSourceProperty", "setAttribute", "property", "param", "addParameter", "withProperty");
    private static final Set<String> AUTH = Set.of("authorization", "proxyauthorization");
    private static final Set<String> LOGIN = Set.of("setBasicAuth", "basicAuthentication", "basicAuth", "credentials");
    private static final Set<String> CONSTRUCTORS = Set.of("PasswordAuthentication", "UsernamePasswordCredentials",
            "BasicAWSCredentials", "UsernamePasswordAuthenticationToken", "BasicCredentials", "PasswordCredential");
    private static final Set<String> DEFAULTS = Set.of("getProperty", "getOrDefault", "getString", "getStringProperty");

    private JavaCredentialSites() {
    }

    public record Argument(Expression value, boolean definite, boolean fallback, boolean authorization) {
        public Argument(Expression value, boolean definite) {
            this(value, definite, false, false);
        }
    }

    public static Optional<Argument> argument(MethodCallExpr call) {
        return arguments(call).stream().findFirst();
    }

    public static List<Argument> arguments(MethodCallExpr call) {
        List<Argument> specific = CredentialApis.call(call);
        if (!specific.isEmpty()) {
            return specific;
        }
        return conventional(call).map(List::of).orElseGet(List::of);
    }

    public static Optional<Argument> conventional(MethodCallExpr call) {
        String name = call.getNameAsString();
        int size = call.getArguments().size();
        if (size == 1 && WRITER.matcher(name).matches()) {
            return Optional.of(new Argument(call.getArgument(0), isHttpHeader(call)));
        }
        if (size == 3 && name.equals("getConnection") && MethodCalls.isStaticCallOn(call, "java.sql.DriverManager")) {
            return Optional.of(new Argument(call.getArgument(2), true));
        }
        if ((size == 2 || size == 3) && LOGIN.contains(name) && DiagnosticMethods.target(call).isEmpty()) {
            return Optional.of(new Argument(call.getArgument(1), isHttpHeader(call)));
        }
        if (size == 2 && (PAIRS.contains(name) || DEFAULTS.contains(name)) && existingEntry(call) == null) {
            return pair(call.getArgument(0), call.getArgument(1), DEFAULTS.contains(name),
                    !DEFAULTS.contains(name) && isHttpHeader(call));
        }
        return Optional.empty();
    }

    /** Для неизменяемой карты с известным ключом значение по умолчанию не используется. */
    public static Expression existingEntry(MethodCallExpr call) {
        if (!call.getNameAsString().equals("getOrDefault") || call.getArguments().size() != 2) {
            return null;
        }
        Expression selected = StringElements.element(call, new ArgumentFacts());
        return selected == call.getArgument(1) ? null : selected;
    }

    public static Optional<Argument> pair(Expression input, Expression value, boolean fallback, boolean knownHeader) {
        String key = text(input).orElse("");
        if (AUTH.contains(CredentialValues.compact(key)) || CredentialApis.authorization(input)) {
            return Optional.of(new Argument(value, knownHeader, fallback, true));
        }
        if (CredentialValues.secretKey(key)) {
            return Optional.of(new Argument(value, knownHeader, fallback, false));
        }
        return Optional.empty();
    }

    public static List<Argument> arguments(ObjectCreationExpr creation) {
        List<Argument> specific = CredentialApis.constructor(creation);
        if (!specific.isEmpty()) {
            return specific;
        }
        String name = creation.getType().getNameAsString();
        if (creation.getArguments().size() == 2 && CONSTRUCTORS.contains(name)
                && DiagnosticMethods.owner(creation).isEmpty()) {
            return List.of(new Argument(creation.getArgument(1), false));
        }
        return List.of();
    }

    public static boolean isHttpHeader(MethodCallExpr call) {
        return call.getScope().filter(scope -> LibraryTypes.isType(scope, "org.springframework.http.HttpHeaders"))
                .isPresent();
    }

    public static Optional<String> text(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isTextBlockLiteralExpr()) {
            return Optional.of(value.asTextBlockLiteralExpr().asString().strip());
        }
        if (value.isStringLiteralExpr()) {
            return Optional.of(value.asStringLiteralExpr().asString());
        }
        if (value.isMethodCallExpr()) {
            MethodCallExpr call = value.asMethodCallExpr();
            if ((call.getNameAsString().equals("toCharArray") || call.getNameAsString().equals("getBytes"))
                    && call.getArguments().size() <= 1 && call.getScope().isPresent()) {
                value = Nodes.unwrap(call.getScope().get());
            } else {
                return Optional.empty();
            }
        }
        return ConstantValues.evaluate(value).filter(String.class::isInstance).map(String.class::cast);
    }
}
