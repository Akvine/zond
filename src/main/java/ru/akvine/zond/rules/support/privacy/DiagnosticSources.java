package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.privacy.PersonalData.Category;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Origin;

import java.util.Locale;
import java.util.Set;

public final class DiagnosticSources {
    private static final Set<String> KEYS = Set.of("name", "value");
    private static final Set<String> BINDINGS = Set.of("RequestParam", "RequestHeader", "CookieValue",
            "PathVariable", "JsonProperty", "SerializedName", "Value", "ConfigProperty", "JsonAlias", "Column", "Param",
            "FormParam", "HeaderParam", "CookieParam", "QueryParam", "PathParam");
    private static final Set<String> READS = Set.of("get", "getOrDefault", "getProperty", "getRequiredProperty",
            "getString", "getHeader", "getHeaders", "getFirst", "getParameter", "getParameterValues",
            "getAttribute", "getCookie", "getenv", "path", "optString", "getValue", "getClaim", "getAsString");
    private static final Set<String> LOOKUPS = Set.of("Map", "HashMap", "TreeMap", "LinkedHashMap",
            "ConcurrentMap", "ConcurrentHashMap", "HttpHeaders", "MultiValueMap", "Properties", "JsonNode",
            "ObjectNode", "JsonObject", "JSONObject", "Environment", "Config", "Document", "Attributes");
    private static final Set<String> COMMON_LOOKUPS = Set.of("params", "properties", "map", "headers",
            "request", "response", "args", "data", "json", "payload", "env", "config", "cookies", "settings",
            "claims", "context", "metadata", "values", "node");
    private static final Set<String> MARKERS = Set.of("Sensitive", "Password", "Secret", "Confidential",
            "SensitiveData", "SecretValue");
    private static final Set<String> MASKS = Set.of("redacted", "hidden", "masked", "omitted", "removed",
            "<hidden>", "<redacted>", "[redacted]", "[hidden]", "[protected]", "[masked]", "null");

    private DiagnosticSources() {
    }

    public static Category personalCategory(Node declaration) {
        Node source = declaration instanceof VariableDeclarator variable
                ? variable.getParentNode().orElse(variable) : declaration;
        if (!(source instanceof NodeWithAnnotations<?> annotated)) {
            return null;
        }
        for (AnnotationExpr annotation : annotated.getAnnotations()) {
            String name = annotation.getName().getIdentifier();
            if (name.equals("Email")) {
                return Category.EMAIL;
            }
            if (BINDINGS.contains(name)) {
                for (Expression attribute : AnnotationValues.expressions(annotation, KEYS)) {
                    Category category = LogBindings.text(attribute).map(PersonalData::named).orElse(null);
                    if (category != null) {
                        return category;
                    }
                }
            }
        }
        return null;
    }

    public static PrivateValue annotation(Node declaration) {
        Node source = declaration instanceof VariableDeclarator variable
                ? variable.getParentNode().orElse(variable) : declaration;
        if (!(source instanceof NodeWithAnnotations<?> annotated)) {
            return PrivateValue.UNKNOWN;
        }
        for (AnnotationExpr annotation : annotated.getAnnotations()) {
            String name = annotation.getName().getIdentifier();
            if (name.equals("Email")) {
                return PrivateValue.data(Category.EMAIL, Origin.ANNOTATION, Confidence.PROBABLE);
            }
            if (MARKERS.contains(name)) {
                return PrivateValue.credential(Origin.ANNOTATION, Confidence.PROBABLE);
            }
            if (!BINDINGS.contains(name)) {
                continue;
            }
            for (Expression attribute : AnnotationValues.expressions(annotation, KEYS)) {
                String key = LogBindings.text(attribute).orElseGet(() ->
                        name.equals("RequestHeader") || name.equals("HeaderParam") ? constant(attribute) : "");
                if (name.equals("Value") && key.startsWith("${") && key.endsWith("}")) {
                    int separator = CredentialValues.separator(key);
                    key = key.substring(2, separator >= 0 ? separator : key.length() - 1);
                }
                PrivateValue result = DiagnosticLabels.key(key, Origin.ANNOTATION);
                if (result.disclosed()) {
                    return result;
                }
            }
        }
        return PrivateValue.UNKNOWN;
    }

    public static PrivateValue read(MethodCallExpr method) {
        String name = method.getNameAsString();
        if (method.getArguments().isEmpty() || !READS.contains(name)) {
            return PrivateValue.UNKNOWN;
        }
        Expression key = method.getArgument(0);
        String label = LogBindings.text(key).orElseGet(() -> constant(key));
        PrivateValue value = DiagnosticLabels.key(label, Origin.KEY);
        if (!value.disclosed()) {
            return PrivateValue.UNKNOWN;
        }
        if (name.equals("getenv") && !MethodCalls.isStaticCallOn(method, "java.lang.System")) {
            return PrivateValue.UNKNOWN;
        }
        if ((name.equals("get") || name.equals("getValue") || name.equals("path") || name.equals("getFirst"))
                && method.getScope().filter(DiagnosticSources::lookup).isEmpty()) {
            return PrivateValue.UNKNOWN;
        }
        return value;
    }

    public static boolean lookup(Expression receiver) {
        String type = LocalTypes.typeOf(receiver).orElse("");
        return LOOKUPS.contains(type) || type.endsWith("Map") || type.endsWith("Headers")
                || type.endsWith("JsonNode") || type.equals("MDC") || type.equals("ThreadContext")
                || COMMON_LOOKUPS.contains(MethodCalls.receiverName(receiver).toLowerCase(Locale.ROOT));
    }

    public static String constant(Expression key) {
        String name = DiagnosticLabels.name(key);
        if (name.isBlank() || !name.equals(name.toUpperCase(Locale.ROOT))) {
            return "";
        }
        return name.replaceFirst("^(?:HEADER_|PARAM_|KEY_)", "").replaceFirst("_(?:HEADER|PARAM|KEY_NAME)$", "");
    }

    public static PrivateValue literal(String value) {
        if (value.isBlank() || value.length() < 80 && (MASKS.contains(value.trim().toLowerCase(Locale.ROOT))
                || value.chars().allMatch(c -> c == '*' || c == '•' || c == '#' || c == '…'))) {
            return PrivateValue.SAFE;
        }
        if (value.length() > 262_144) {
            return PrivateValue.UNKNOWN;
        }
        PrivateValue[] result = {PrivateValue.UNKNOWN};
        InlineCredentials.scan(value, match -> {
            Confidence confidence = switch (match.type()) {
                case ASSIGNMENT, COOKIE, COMMAND -> Confidence.PROBABLE;
                default -> Confidence.CONFIRMED;
            };
            result[0] = result[0].or(PrivateValue.credential(Origin.LITERAL, confidence));
        });
        SensitiveFindings.identifiers(value, category ->
                result[0] = result[0].or(PrivateValue.data(category, Origin.LITERAL, Confidence.PROBABLE)));
        PersonalData.addresses(value, address -> {
            if (!address.example() && !address.service() && !PersonalData.userInfo(value, address)) {
                result[0] = result[0].or(PrivateValue.data(Category.EMAIL, Origin.LITERAL, Confidence.PROBABLE));
            }
        });
        return result[0];
    }
}
