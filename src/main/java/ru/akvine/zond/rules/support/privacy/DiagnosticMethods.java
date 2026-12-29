package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.ConcreteReceiver;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.FactoryInputs;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.MessageArguments;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.RenderFormat;

import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class DiagnosticMethods {
    private static final Set<String> METRICS = Set.of("length", "size", "count", "hashCode", "identityHashCode",
            "isBlank", "isEmpty", "isPresent", "isNull", "isNotEmpty", "equals", "equalsIgnoreCase", "isEqual",
            "matches", "contains", "containsKey", "hasText", "nonNull", "startsWith", "endsWith", "compareTo",
            "getClass", "indexOf", "lastIndexOf", "getLength", "getSize", "isValid", "isEnabled");
    private static final Set<String> RECEIVER = Set.of("toString", "getBytes", "toCharArray", "trim", "strip",
            "stripLeading", "stripTrailing", "toUpperCase", "toLowerCase", "get", "getValue", "getFirst",
            "getLast", "asText", "textValue", "getAsString", "toPlainString", "repeat", "toList", "toArray",
            "toJSONString", "toPrettyString", "getTokenValue", "getPassword", "reversed", "reverse");
    private static final Set<String> FIRST = Set.of("valueOf", "copyValueOf", "requireNonNull", "copyOf", "toJson",
            "toJsonTree", "writeValueAsString", "writeValueAsBytes", "serialize", "deepToString", "wrap", "quote",
            "encode", "encodeToString", "encodeBase64", "encodeBase64String", "encodeHexString", "formatHex",
            "escapeHtml", "escapeHtml4", "escapeJson", "escapeJava", "urlEncode", "urlDecode");
    private static final Set<String> ALL = Set.of("concat", "join", "append", "insert", "add", "orElse",
            "orElseGet", "asList", "of", "ofNullable", "ofEntries", "entry", "singleton", "singletonList",
            "singletonMap", "requireNonNullElse", "requireNonNullElseGet", "defaultIfEmpty", "defaultIfBlank",
            "defaultString", "firstNonNull", "toString", "build", "toUriString");
    private static final Set<String> PASSING_CONSTRUCTORS = Set.of("String", "StringBuilder", "StringBuffer",
            "StringJoiner", "BigInteger", "BigDecimal");

    private DiagnosticMethods() {
    }

    public static boolean metric(String name) {
        return METRICS.contains(name);
    }

    public static boolean passesReceiver(String name) {
        return RECEIVER.contains(name) || ALL.contains(name);
    }

    /** String.join выводит разделитель только между элементами. */
    public static boolean omitsSeparator(MethodCallExpr method, MessageArguments messages) {
        if (!method.getNameAsString().equals("join") || method.getArguments().size() > 2
                || !LibrarySymbols.on(method, "java.lang.String")) {
            return false;
        }
        if (method.getArguments().size() < 2) {
            return true;
        }
        Expression input = method.getArgument(1);
        if (FactoryInputs.referenceArray(input)) {
            FactoryInputs contents = messages.snapshot(input);
            return contents != null && contents.values().size() < 2;
        }
        Expression value = LocalTypes.initialExpression(input);
        if (value instanceof MethodCallExpr call && ContainerValues.kind(value) == ContainerValues.Kind.SEQUENCE) {
            return FactoryInputs.arguments(call).values().size() < 2;
        }
        String type = LocalTypes.typeOf(input).orElse("");
        return type.equals("String") || type.equals("CharSequence") || type.equals("StringBuilder")
                || type.equals("StringBuffer") || value.isStringLiteralExpr();
    }

    public static boolean passesFirst(String name) {
        return FIRST.contains(name);
    }

    public static boolean passesAll(String name) {
        return ALL.contains(name);
    }

    public static boolean constructor(String name) {
        return PASSING_CONSTRUCTORS.contains(name);
    }

    public static boolean wrapsValue(MethodCallExpr method, RenderFormat format) {
        String name = method.getNameAsString();
        if (name.equals("requireNonNull") && !method.getArguments().isEmpty()) {
            return MethodCalls.isStaticCallOn(method, "java.util.Objects");
        }
        return format == RenderFormat.JACKSON && method.getArguments().size() == 1
                && (name.equals("of") || name.equals("ofNullable"))
                && MethodCalls.isStaticCallOn(method, "java.util.Optional");
    }

    public static Optional<RenderFormat> serializer(MethodCallExpr method) {
        String name = method.getNameAsString();
        if (!name.equals("toJson") && !name.equals("writeValueAsString") && !name.equals("writeValueAsBytes")) {
            return Optional.empty();
        }
        Expression scope = method.getScope().orElse(null);
        if (scope == null || owner(scope).isPresent()) {
            return Optional.empty();
        }
        String type = scope.isObjectCreationExpr() ? scope.asObjectCreationExpr().getType().getNameAsString()
                : LocalTypes.typeOf(scope).orElse("");
        if (name.equals("toJson") && type.equals("Gson")) {
            return Optional.of(RenderFormat.GSON);
        }
        if (type.equals("ObjectMapper") || type.equals("JsonMapper") || type.equals("ObjectWriter")) {
            return Optional.of(RenderFormat.JACKSON);
        }
        return Optional.empty();
    }

    public static Optional<TypeDeclaration<?>> owner(Expression scope) {
        if (scope.isThisExpr()) {
            return enclosing(scope);
        }
        return ConcreteReceiver.owner(scope);
    }

    public static Optional<TypeDeclaration<?>> enclosing(Node node) {
        Node current = node;
        while (current != null) {
            if (current instanceof TypeDeclaration<?> declaration) {
                return Optional.of(declaration);
            }
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    public static Optional<MethodDeclaration> target(MethodCallExpr method) {
        Optional<TypeDeclaration<?>> type = method.getScope().isPresent()
                ? owner(method.getScope().get()) : enclosing(method);
        return type.flatMap(declaration -> MethodCalls.findCallee(method, declaration))
                .filter(declaration -> declaration.getBody().isPresent());
    }

    public static List<Expression> returns(Node boundary) {
        return boundary.findAll(ReturnStmt.class).stream()
                .filter(statement -> !Nodes.isInNestedScope(statement, boundary))
                .filter(statement -> !ConstantValues.isUnreachable(statement, boundary))
                .flatMap(statement -> statement.getExpression().stream()).toList();
    }
}
