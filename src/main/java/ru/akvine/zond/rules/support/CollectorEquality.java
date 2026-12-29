package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;

import java.util.List;
import java.util.Set;

import static ru.akvine.zond.rules.support.KeyEquality.STANDARD;
import static ru.akvine.zond.rules.support.KeyEquality.UNKNOWN;

/** У результата collect тип Map или Set сам по себе не доказывает способ сравнения ключей. */
public final class CollectorEquality {
    private static final Set<String> VIEWS = Set.of("unmodifiableMap", "unmodifiableSet", "synchronizedMap",
            "synchronizedSet", "unmodifiableSortedMap", "unmodifiableNavigableMap", "unmodifiableSortedSet",
            "unmodifiableNavigableSet", "synchronizedSortedMap", "synchronizedSortedSet");
    private static final Set<String> CONCURRENT = Set.of("ConcurrentHashMap", "ConcurrentSkipListMap",
            "ConcurrentSkipListSet", "CopyOnWriteArraySet");
    private static final int LIMIT = 12;
    private static final int MAX_EXPRESSIONS = 64;

    private final LocalDefinitions definitions;
    private final boolean requireEquals;
    private int remaining = MAX_EXPRESSIONS;

    public CollectorEquality(LocalDefinitions definitions) {
        this(definitions, false);
    }

    /** В упорядоченных коллекциях уникальность ключа проверяется через compareTo или компаратор. */
    public CollectorEquality(LocalDefinitions definitions, boolean requireEquals) {
        this.definitions = definitions;
        this.requireEquals = requireEquals;
    }

    public KeyEquality collector(Expression expression, int depth) {
        if (depth >= LIMIT || --remaining < 0) {
            return UNKNOWN;
        }
        Expression current = definitions.source(expression);
        if (!(current instanceof MethodCallExpr call) || !LibrarySymbols.on(call, "java.util.stream.Collectors")) {
            return UNKNOWN;
        }
        int arity = call.getArguments().size();
        return switch (call.getNameAsString()) {
            case "toSet", "toUnmodifiableSet" -> arity == 0 ? STANDARD : UNKNOWN;
            case "toCollection" -> arity == 1 ? supplier(call.getArgument(0), depth + 1) : UNKNOWN;
            case "toMap", "toConcurrentMap" -> arity == 4 ? supplier(call.getArgument(3), depth + 1)
                    : arity == 2 || arity == 3 ? STANDARD : UNKNOWN;
            case "toUnmodifiableMap" -> arity == 2 || arity == 3 ? STANDARD : UNKNOWN;
            case "groupingBy", "groupingByConcurrent" -> arity == 3 ? supplier(call.getArgument(1), depth + 1)
                    : arity == 1 || arity == 2 ? STANDARD : UNKNOWN;
            case "partitioningBy" -> arity == 1 || arity == 2 ? STANDARD : UNKNOWN;
            case "collectingAndThen" -> arity == 2 && preservesKeys(definitions.source(call.getArgument(1)))
                    ? collector(call.getArgument(0), depth + 1) : UNKNOWN;
            case "filtering", "mapping", "flatMapping" -> arity == 2 ? collector(call.getArgument(1), depth + 1) : UNKNOWN;
            default -> UNKNOWN;
        };
    }

    public KeyEquality supplier(Expression expression, int depth) {
        if (depth >= LIMIT || --remaining < 0) {
            return UNKNOWN;
        }
        Expression current = Nodes.unwrap(expression);
        if (current instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("new")
                && reference.getScope().isTypeExpr()) {
            Type type = reference.getScope().asTypeExpr().getType();
            if (!standardLibrary(type)) {
                return UNKNOWN;
            }
            String name = type.asClassOrInterfaceType().getNameAsString();
            return requireEquals ? KeyEquality.byType(name) : KeyEquality.defaultConstructor(name);
        }
        if (current instanceof LambdaExpr lambda && lambda.getParameters().isEmpty()) {
            Expression body = lambda.getExpressionBody().map(Nodes::unwrap).orElse(null);
            if (body instanceof ObjectCreationExpr object && standardLibrary(object.getType())) {
                return requireEquals ? KeyEquality.byType(object.getType().getNameAsString())
                        : KeyEquality.of(object, definitions);
            }
            if (body instanceof MethodCallExpr call && call.getNameAsString().equals("newSetFromMap")
                    && call.getArguments().size() == 1 && LibrarySymbols.on(call, "java.util.Collections")) {
                return KeyEquality.of(call.getArgument(0), definitions);
            }
            return UNKNOWN;
        }
        List<Expression> choices = definitions.alternatives(current);
        if (choices.isEmpty()) {
            return UNKNOWN;
        }
        KeyEquality equality = STANDARD;
        for (Expression choice : choices) {
            KeyEquality candidate = supplier(choice, depth + 1);
            if (candidate == KeyEquality.CUSTOM) {
                return candidate;
            }
            if (candidate == UNKNOWN) {
                equality = UNKNOWN;
            }
        }
        return equality;
    }

    public static boolean standardLibrary(Type type) {
        if (!type.isClassOrInterfaceType()) {
            return false;
        }
        String name = type.asClassOrInterfaceType().getNameAsString();
        String path = CONCURRENT.contains(name) ? "java.util.concurrent." : "java.util.";
        return LibraryTypes.compatible(type, path + name);
    }

    public boolean comparesElements(Expression expression) {
        Expression value = definitions.source(expression);
        if (!(value instanceof MethodCallExpr call) || collector(call, 0) != STANDARD) {
            return false;
        }
        return switch (call.getNameAsString()) {
            case "toSet", "toUnmodifiableSet", "toCollection" -> true;
            case "toMap", "toConcurrentMap", "toUnmodifiableMap", "groupingBy", "groupingByConcurrent" ->
                    !call.getArguments().isEmpty() && identity(definitions.source(call.getArgument(0)));
            default -> false;
        };
    }

    public static boolean identity(Expression expression) {
        Expression key = Nodes.unwrap(expression);
        if (key instanceof MethodCallExpr call && call.getNameAsString().equals("identity")
                && call.getArguments().isEmpty()) {
            return LibrarySymbols.on(call, "java.util.function.Function");
        }
        if (!(key instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1) {
            return false;
        }
        Expression body = lambda.getExpressionBody().map(Nodes::unwrap).orElse(null);
        if (body != null && body.isCastExpr() && body.asCastExpr().getType().isReferenceType()) {
            body = Nodes.unwrap(body.asCastExpr().getExpression());
        }
        return body != null && body.isNameExpr()
                && body.asNameExpr().getNameAsString().equals(lambda.getParameter(0).getNameAsString());
    }

    public static boolean preservesKeys(Expression finisher) {
        if (identity(finisher)) {
            return true;
        }
        if (finisher instanceof MethodReferenceExpr ref && VIEWS.contains(ref.getIdentifier())) {
            return ref.getScope().isTypeExpr()
                    && LibraryTypes.compatible(ref.getScope().asTypeExpr().getType(), "java.util.Collections");
        }
        if (!(finisher instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1
                || !(lambda.getExpressionBody().orElse(null) instanceof MethodCallExpr call)
                || call.getArguments().size() != 1 || !VIEWS.contains(call.getNameAsString())
                || !LibrarySymbols.on(call, "java.util.Collections")) {
            return false;
        }
        Expression argument = Nodes.unwrap(call.getArgument(0));
        return argument.isNameExpr()
                && argument.asNameExpr().getNameAsString().equals(lambda.getParameter(0).getNameAsString());
    }
}
