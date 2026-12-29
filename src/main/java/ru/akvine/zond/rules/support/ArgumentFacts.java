package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;

import ru.akvine.zond.rules.support.text.CharacterTests;

import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Доказанные константы одного вызова. Неизвестный флаг не отсекает ни одну ветку. */
public final class ArgumentFacts {
    private static final int MAX_DEPTH = 10;
    private static final Object NULL_ARGUMENT = new Object();
    private final Map<Node, Object> values = new IdentityHashMap<>();
    private Map<Expression, Boolean> conditions;
    private Map<Node, Set<Object>> exclusions;
    private Map<Node, Boolean> nullChecks;

    public void assume(Expression test, boolean result) {
        if (conditions == null) {
            conditions = new IdentityHashMap<>();
        }
        conditions.put(Nodes.unwrap(test), result);
    }

    public void bind(Parameter parameter, Object value) {
        if (!ConstantValues.isReassigned(parameter)) {
            values.put(parameter, value);
        }
    }

    public ArgumentFacts lambda(Parameter parameter, String text) {
        ArgumentFacts nested = new ArgumentFacts();
        nested.values.putAll(values);
        if (conditions != null) {
            nested.conditions = new IdentityHashMap<>(conditions);
        }
        if (nullChecks != null) {
            nested.nullChecks = new IdentityHashMap<>(nullChecks);
        }
        if (exclusions != null) {
            exclusions.forEach((source, set) -> set.forEach(value -> nested.assumeDifferent(source, value)));
        }
        if (text != null) {
            nested.bind(parameter, text);
        }
        if (!ConstantValues.isReassigned(parameter)) {
            nested.assumeNullness(parameter, false);
        }
        return nested;
    }

    public void assumeValue(Node declaration, Object value) {
        values.put(declaration, value);
    }

    public void assumeDifferent(Node declaration, Object value) {
        if (exclusions == null) {
            exclusions = new IdentityHashMap<>();
        }
        exclusions.computeIfAbsent(declaration, ignored -> new HashSet<>()).add(value);
    }

    public void assumeNullness(Node declaration, boolean absent) {
        if (nullChecks == null) {
            nullChecks = new IdentityHashMap<>();
        }
        nullChecks.put(declaration, absent);
    }

    public boolean excludes(Expression expression, Object value) {
        if (exclusions == null || value == null) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(LocalTypes.aliasReference(expression)).orElse(null);
        return exclusions.getOrDefault(declared, Set.of()).contains(value);
    }

    public void bindNull(Parameter parameter) {
        bind(parameter, NULL_ARGUMENT);
    }

    public Optional<Object> constant(Expression input) {
        return resolve(input, 0);
    }

    public Optional<Object> resolve(Expression input, int depth) {
        if (depth > MAX_DEPTH) {
            return Optional.empty();
        }
        Expression value = Nodes.unwrap(input);
        if (conditions != null && conditions.containsKey(value)) {
            return Optional.of(conditions.get(value));
        }
        if (!values.isEmpty() || conditions != null || exclusions != null || nullChecks != null) {
            if (value.isNameExpr()) {
                Node declaration = LocalTypes.findDeclaration(value).orElse(null);
                if (values.containsKey(declaration)) {
                    Object bound = values.get(declaration);
                    return bound == NULL_ARGUMENT ? Optional.empty() : Optional.of(bound);
                }
                Expression initial = LocalTypes.initialExpression(value);
                if (initial != value) {
                    return resolve(initial, depth + 1);
                }
            }
            if (value instanceof MethodCallExpr call) {
                if (call.getNameAsString().equals("length") && call.getArguments().isEmpty() && call.getScope().isPresent()) {
                    String receiver = text(call.getScope().get());
                    if (receiver != null) {
                        return Optional.of((long) receiver.length());
                    }
                }
                Optional<Boolean> result = predicate(call);
                if (result.isPresent()) {
                    return Optional.of(result.get());
                }
            }
            if (value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
                return resolve(unary.getExpression(), depth + 1).filter(Boolean.class::isInstance)
                        .map(known -> !((Boolean) known));
            }
            if (value.isConditionalExpr()) {
                Optional<Object> known = resolve(value.asConditionalExpr().getCondition(), depth + 1);
                if (known.orElse(null) instanceof Boolean selected) {
                    return resolve(selected ? value.asConditionalExpr().getThenExpr()
                            : value.asConditionalExpr().getElseExpr(), depth + 1);
                }
            }
            if (value instanceof BinaryExpr binary) {
                if (binary.getOperator() == BinaryExpr.Operator.EQUALS || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS) {
                    Optional<Boolean> leftNull = nullness(binary.getLeft());
                    Optional<Boolean> rightNull = nullness(binary.getRight());
                    if (leftNull.isPresent() && rightNull.isPresent() && (leftNull.get() || rightNull.get())) {
                        return Optional.of(leftNull.equals(rightNull) == (binary.getOperator() == BinaryExpr.Operator.EQUALS));
                    }
                }
                Object left = resolve(binary.getLeft(), depth + 1).orElse(null);
                if (decisive(binary.getOperator(), left)) {
                    return Optional.of(left);
                }
                Object right = resolve(binary.getRight(), depth + 1).orElse(null);
                if (decisive(binary.getOperator(), right)) {
                    return Optional.of(right);
                }
                if ((binary.getOperator() == BinaryExpr.Operator.EQUALS || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)
                        && (excludes(binary.getLeft(), right) || excludes(binary.getRight(), left))) {
                    return Optional.of(binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS);
                }
                if (left instanceof Long a && right instanceof Long b) {
                    Optional<Boolean> result = compare(binary, a, b);
                    if (result.isPresent()) {
                        return Optional.of(result.get());
                    }
                }
                if (left instanceof Boolean a && right instanceof Boolean b) {
                    return switch (binary.getOperator()) {
                        case AND -> Optional.of(a && b);
                        case OR -> Optional.of(a || b);
                        case EQUALS -> Optional.of(a.equals(b));
                        case NOT_EQUALS -> Optional.of(!a.equals(b));
                        default -> Optional.empty();
                    };
                }
            }
        }
        return ConstantValues.evaluate(value);
    }

    public static Optional<Boolean> compare(BinaryExpr binary, long left, long right) {
        return switch (binary.getOperator()) {
            case LESS -> Optional.of(left < right);
            case LESS_EQUALS -> Optional.of(left <= right);
            case GREATER -> Optional.of(left > right);
            case GREATER_EQUALS -> Optional.of(left >= right);
            case EQUALS, NOT_EQUALS -> integral(binary.getLeft()) || integral(binary.getRight())
                    ? Optional.of((left == right) == (binary.getOperator() == BinaryExpr.Operator.EQUALS))
                    : Optional.empty();
            default -> Optional.empty();
        };
    }

    /** Для двух ссылочных типов == сравнивает объекты, даже если числовые значения известны. */
    public static boolean integral(Expression input) {
        Expression value = Nodes.unwrap(input);
        return value.isIntegerLiteralExpr() || value.isLongLiteralExpr() || value.isCharLiteralExpr()
                || switch (LocalTypes.typeOf(value).orElse("")) {
                    case "byte", "short", "int", "long", "char" -> true;
                    default -> false;
                };
    }

    public Optional<Boolean> predicate(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (name.equals("allMatch")) {
            return CharacterTests.all(call, this);
        }
        if (call.getArguments().size() == 1 && call.getScope().isPresent()
                && (name.equals("equals") || name.equals("equalsIgnoreCase") || name.equals("matches")
                || name.equals("startsWith") || name.equals("endsWith") || name.equals("contains"))) {
            String left = text(call.getScope().get());
            String right = text(call.getArgument(0));
            if (left != null && right != null) {
                return switch (name) {
                    case "equals" -> Optional.of(left.equals(right));
                    case "equalsIgnoreCase" -> Optional.of(left.equalsIgnoreCase(right));
                    case "startsWith" -> Optional.of(left.startsWith(right));
                    case "endsWith" -> Optional.of(left.endsWith(right));
                    case "contains" -> Optional.of(left.contains(right));
                    default -> RegexFacts.analyze(right, '\0').filter(facts -> !facts.canMatch(left)).map(ignored -> false);
                };
            }
            if (left != null && (name.equals("equals") || name.equals("equalsIgnoreCase"))
                    && nullness(call.getArgument(0)).orElse(false)) {
                return Optional.of(false);
            }
        }
        if (call.getArguments().size() == 1 && (name.equals("isNull") || name.equals("nonNull"))
                && LibrarySymbols.on(call, "java.util.Objects")) {
            return nullness(call.getArgument(0)).map(absent -> absent == name.equals("isNull"));
        }
        if (call.getArguments().isEmpty() && (name.equals("isEmpty") || name.equals("isBlank"))
                && call.getScope().isPresent()) {
            String value = text(call.getScope().get());
            if (value != null) {
                return Optional.of(name.equals("isEmpty") ? value.isEmpty() : value.isBlank());
            }
        }
        return Optional.empty();
    }

    public String text(Expression input) {
        return text(input, 0);
    }

    public String text(Expression input, int depth) {
        if (depth > MAX_DEPTH) {
            return null;
        }
        Expression value = LocalTypes.initialExpression(input);
        if (value.isStringLiteralExpr()) {
            return value.asStringLiteralExpr().asString();
        }
        if (LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter parameter
                && values.get(parameter) instanceof String text && (parameter.getType().isUnknownType()
                || LibraryTypes.isType(parameter.getType(), "java.lang.String"))) {
            return text;
        }
        if (value instanceof MethodCallExpr call && call.getArguments().isEmpty() && call.getScope().isPresent()
                && (call.getNameAsString().equals("trim") || call.getNameAsString().equals("strip"))) {
            String receiver = text(call.getScope().get(), depth + 1);
            if (receiver != null) {
                return call.getNameAsString().equals("trim") ? receiver.trim() : receiver.strip();
            }
        }
        return value.isNameExpr() || value.isFieldAccessExpr() ? FullMatchChecks.string(value).orElse(null) : null;
    }

    /** Известны false && x, x && false, true || x и x || true при любом значении x. */
    public static boolean decisive(BinaryExpr.Operator operator, Object value) {
        return operator == BinaryExpr.Operator.AND && Boolean.FALSE.equals(value)
                || operator == BinaryExpr.Operator.OR && Boolean.TRUE.equals(value);
    }

    public Optional<Boolean> condition(Expression input) {
        return constant(input).filter(Boolean.class::isInstance).map(Boolean.class::cast);
    }

    /** Пустой Optional обозначает неизвестное значение, отдельно от явного null. */
    public Optional<Boolean> nullness(Expression input) {
        if (nullChecks != null) {
            Node declared = LocalTypes.findDeclaration(LocalTypes.aliasReference(input)).orElse(null);
            if (nullChecks.containsKey(declared)) {
                return Optional.of(nullChecks.get(declared));
            }
        }
        Expression current = LocalTypes.initialExpression(input);
        for (int step = 0; step < MAX_DEPTH && current.isCastExpr()
                && current.asCastExpr().getType().isReferenceType(); step++) {
            current = LocalTypes.initialExpression(current.asCastExpr().getExpression());
        }
        if (current.isLiteralExpr()) {
            return Optional.of(current.isNullLiteralExpr());
        }
        if (LocalTypes.findDeclaration(current).orElse(null) instanceof Parameter parameter && values.containsKey(parameter)) {
            return Optional.of(values.get(parameter) == NULL_ARGUMENT);
        }
        return Optional.empty();
    }

    public ArgumentFacts invoke(MethodCallExpr site, MethodDeclaration target) {
        return invoke(site.getArguments(), target);
    }

    public ArgumentFacts invoke(List<Expression> inputs, CallableDeclaration<?> target) {
        ArgumentFacts nested = new ArgumentFacts();
        int size = Math.min(inputs.size(), target.getParameters().size());
        for (int i = 0; i < size; i++) {
            Parameter parameter = target.getParameter(i);
            if (!parameter.isVarArgs()) {
                Expression actual = inputs.get(i);
                Optional<Boolean> absent = nullness(actual);
                if (absent.orElse(false)) {
                    nested.bindNull(parameter);
                } else {
                    constant(actual).ifPresent(value -> nested.bind(parameter, value));
                    if (absent.isPresent() && !nested.values.containsKey(parameter) && !ConstantValues.isReassigned(parameter)) {
                        nested.assumeNullness(parameter, false);
                    }
                }
                if (exclusions != null && !ConstantValues.isReassigned(parameter)) {
                    Node source = LocalTypes.findDeclaration(LocalTypes.aliasReference(actual)).orElse(null);
                    for (Object value : exclusions.getOrDefault(source, Set.of())) {
                        nested.assumeDifferent(parameter, value);
                    }
                }
            }
        }
        return nested;
    }

    public boolean reachable(Node site, Node boundary) {
        if (ConstantValues.isUnreachable(site, boundary, this::condition, this::constant)) {
            return false;
        }
        Node child = site;
        while (child != boundary && child.getParentNode().isPresent()) {
            Node parent = child.getParentNode().get();
            if (parent instanceof BlockStmt block && exitsBefore(block, child)) {
                return false;
            }
            child = parent;
        }
        return true;
    }

    public boolean exitsBefore(BlockStmt block, Node site) {
        for (Statement statement : block.getStatements()) {
            if (statement == site) {
                break;
            }
            if (statement instanceof IfStmt guard) {
                Optional<Boolean> known = condition(guard.getCondition());
                if (known.isPresent()) {
                    Statement chosen = known.get() ? guard.getThenStmt() : guard.getElseStmt().orElse(null);
                    if (chosen != null && TaskSignals.exits(chosen)) {
                        return true;
                    }
                }
            } else if (statement.isThrowStmt() || statement.isReturnStmt()) {
                return true;
            }
        }
        return false;
    }
}
