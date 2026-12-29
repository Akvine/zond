package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.flow.IntegralRange;
import ru.akvine.zond.rules.streams.StreamCardinality;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IntWidening;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/** Доказательство для одной точки сужения. Циклические зависимости и неизвестные вызовы расширяют диапазон. */
public final class NarrowingRanges {
    private static final int MAX_DEPTH = 16;
    private static final int MAX_EXPRESSIONS = 256;
    private static final IntegralRange UNKNOWN = IntegralRange.full(true);

    private final Map<Node, IntegralRange> arguments = new IdentityHashMap<>();
    private final Map<Node, ReachingDefinitions> definitions = new IdentityHashMap<>();
    private final Set<Node> active = Collections.newSetFromMap(new IdentityHashMap<>());
    private int remaining = MAX_EXPRESSIONS;

    public static boolean fits(Expression expression, String target) {
        NarrowingRanges analysis = new NarrowingRanges();
        if (Nodes.unwrap(expression) instanceof MethodCallExpr call && analysis.extractsOptionalLong(call)
                && analysis.optionalValue(call.getScope().orElseThrow(), 0) == null) {
            // Пустой OptionalLong прерывает выполнение до приведения. Его проверяет jr:330.
            return true;
        }
        IntegralRange result = analysis.evaluate(expression);
        IntegralRange limit = IntegralRange.type(target);
        return result.min() >= limit.min() && result.max() <= limit.max();
    }

    public IntegralRange evaluate(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (--remaining < 0 || active.size() >= MAX_DEPTH || !active.add(value)) {
            return UNKNOWN;
        }
        try {
            return range(value);
        } finally {
            active.remove(value);
        }
    }

    private IntegralRange range(Expression value) {
        if (value.isLiteralExpr()) {
            return ShiftBounds.constant(value).map(n -> IntegralRange.constant(n, value.isLongLiteralExpr()))
                    .orElse(UNKNOWN);
        }
        if (value instanceof BinaryExpr binary) {
            return evaluate(binary.getLeft()).arithmetic(binary.getOperator(), evaluate(binary.getRight()));
        }
        if (value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.MINUS) {
            return IntegralRange.constant(0, false).arithmetic(BinaryExpr.Operator.MINUS, evaluate(unary.getExpression()));
        }
        if (value.isCastExpr()) {
            return convert(evaluate(value.asCastExpr().getExpression()), value.asCastExpr().getTypeAsString());
        }
        if (value.isConditionalExpr()) {
            return evaluate(value.asConditionalExpr().getThenExpr()).union(evaluate(value.asConditionalExpr().getElseExpr()));
        }
        if (value instanceof MethodCallExpr call) {
            return result(call);
        }
        IntegralRange limit = IntWidening.primitiveLimit(value);
        if (limit != null) {
            return limit;
        }
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        if (declared instanceof VariableDeclarator variable) {
            return convert(variable(value, variable), variable.getTypeAsString());
        }
        if (declared instanceof Parameter parameter) {
            if (ConstantValues.isReassigned(parameter)) {
                return convert(assigned(value, parameter), parameter.getTypeAsString());
            }
            IntegralRange known = arguments.get(parameter);
            return convert(known != null ? known : incoming(parameter), parameter.getTypeAsString());
        }
        return convert(UNKNOWN, LocalTypes.typeOf(value).orElse(""));
    }

    private IntegralRange variable(Expression value, VariableDeclarator variable) {
        if (variable.getParentNode().orElse(null) instanceof FieldDeclaration field && !field.isFinal()) {
            return UNKNOWN;
        }
        if (!ConstantValues.isReassigned(variable)) {
            return variable.getInitializer().map(this::evaluate).orElse(UNKNOWN);
        }
        return assigned(value, variable);
    }

    public Set<Node> writes(Expression value) {
        if (!(value instanceof NameExpr name)) {
            return Set.of();
        }
        return Nodes.enclosingCallable(name).flatMap(method -> definitions
                .computeIfAbsent(method, ReachingDefinitions::forValueReads).definitionsOf(name)).orElse(Set.of());
    }

    public IntegralRange assigned(Expression value, Node declaration) {
        IntegralRange merged = null;
        for (Node write : writes(value)) {
            IntegralRange part;
            if (write == declaration && write instanceof VariableDeclarator variable && variable.getInitializer().isPresent()) {
                part = evaluate(variable.getInitializer().get());
            } else if (write == declaration && write instanceof Parameter parameter) {
                part = arguments.containsKey(parameter) ? arguments.get(parameter) : incoming(parameter);
            } else if (write instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                    && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == declaration) {
                part = evaluate(assignment.getValue());
            } else {
                return UNKNOWN;
            }
            merged = merged == null ? part : merged.union(part);
        }
        return merged == null ? UNKNOWN : merged;
    }

    private boolean extractsOptionalLong(MethodCallExpr call) {
        return call.getArguments().isEmpty() && call.getScope().isPresent()
                && (call.getNameAsString().equals("getAsLong") || call.getNameAsString().equals("orElseThrow"));
    }

    /** null означает отсутствие нормального возврата. Неизвестный результат сохраняет весь диапазон long. */
    private IntegralRange optionalValue(Expression expression, int depth) {
        if (depth >= MAX_DEPTH || --remaining < 0) {
            return UNKNOWN;
        }
        Expression value = LocalTypes.initialExpression(expression);
        if (value.isConditionalExpr()) {
            IntegralRange left = optionalValue(value.asConditionalExpr().getThenExpr(), depth + 1);
            IntegralRange right = optionalValue(value.asConditionalExpr().getElseExpr(), depth + 1);
            if (left == null || right == null) {
                return left == null ? right : left;
            }
            return left.union(right);
        }
        if (!(value instanceof MethodCallExpr factory) || !LibrarySymbols.qualified(factory, "java.util.OptionalLong")) {
            return UNKNOWN;
        }
        if (factory.getNameAsString().equals("empty") && factory.getArguments().isEmpty()) {
            return null;
        }
        return factory.getNameAsString().equals("of") && factory.getArguments().size() == 1
                ? evaluate(factory.getArgument(0)).cast("long") : UNKNOWN;
    }

    private IntegralRange result(MethodCallExpr call) {
        if (JdbcLobLength.matches(call)) {
            return IntegralRange.of(0, Long.MAX_VALUE, true);
        }
        if (call.getArguments().size() == 2 && (call.getNameAsString().equals("min")
                || call.getNameAsString().equals("max")) && LibrarySymbols.on(call, "java.lang.Math")) {
            IntegralRange left = evaluate(call.getArgument(0));
            IntegralRange right = evaluate(call.getArgument(1));
            boolean wide = left.wide() || right.wide();
            if (call.getNameAsString().equals("min")) {
                return IntegralRange.of(Math.min(left.min(), right.min()), Math.min(left.max(), right.max()), wide);
            }
            return IntegralRange.of(Math.max(left.min(), right.min()), Math.max(left.max(), right.max()), wide);
        }
        DataSizeConversion size = DataSizeConversion.of(call).orElse(null);
        if (size != null) {
            return size.range(this);
        }
        long count = StreamCardinality.countLimit(call);
        if (count >= 0) {
            return IntegralRange.of(0, count, true);
        }
        if (extractsOptionalLong(call)) {
            IntegralRange optional = optionalValue(call.getScope().orElseThrow(), 0);
            return optional == null ? UNKNOWN : optional;
        }
        if (call.getNameAsString().equals("orElse") && call.getScope().isPresent() && call.getArguments().size() == 1) {
            IntegralRange optional = optionalValue(call.getScope().get(), 0);
            IntegralRange fallback = evaluate(call.getArgument(0)).cast("long");
            return optional == null ? fallback : optional.union(fallback);
        }
        IntegralRange argument = call.getArguments().size() == 1 ? evaluate(call.getArgument(0)) : UNKNOWN;
        IntegralRange library = NarrowingLibraryCalls.result(call, argument);
        if (library != null) {
            return library;
        }
        TypeDeclaration<?> owner = call.findAncestor(TypeDeclaration.class).orElse(null);
        if (owner != null && call.getScope().filter(scope -> !scope.isThisExpr()).isEmpty()) {
            MethodDeclaration method = MethodCalls.findCallee(call, owner).orElse(null);
            if (method != null && method.isPrivate() && !method.getParameters().stream().anyMatch(Parameter::isVarArgs)
                    && method.getParameters().size() == call.getArguments().size() && active.add(method)) {
                try {
                    for (int i = 0; i < method.getParameters().size(); i++) {
                        Expression actual = call.getArgument(i);
                        arguments.put(method.getParameter(i), call.getArguments().size() == 1 ? argument : evaluate(actual));
                    }
                    return convert(returns(method), method.getTypeAsString());
                } finally {
                    method.getParameters().forEach(arguments::remove);
                    active.remove(method);
                }
            }
        }
        return convert(UNKNOWN, LocalTypes.typeOf(call).orElse(""));
    }

    private IntegralRange returns(MethodDeclaration method) {
        IntegralRange merged = null;
        for (ReturnStmt exit : method.findAll(ReturnStmt.class)) {
            if (exit.getExpression().isEmpty() || Nodes.isInNestedScope(exit, method) || excluded(exit, method)) {
                continue;
            }
            IntegralRange part = evaluate(exit.getExpression().get());
            merged = merged == null ? part : merged.union(part);
        }
        return merged == null ? UNKNOWN : merged;
    }

    private boolean excluded(ReturnStmt exit, MethodDeclaration method) {
        Node child = exit;
        while (child != method) {
            Node parent = child.getParentNode().orElse(null);
            if (parent == null) {
                break;
            }
            if (parent instanceof IfStmt branch && Nodes.unwrap(branch.getCondition()) instanceof BinaryExpr test
                    && (test.getOperator() == BinaryExpr.Operator.EQUALS
                    || test.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
                boolean equality = test.getOperator() == BinaryExpr.Operator.EQUALS;
                if (equality == (branch.getThenStmt() == child)
                        && !evaluate(test.getLeft()).overlaps(evaluate(test.getRight()))) {
                    return true;
                }
            }
            child = parent;
        }
        return false;
    }

    // Для аргумента, используемого прямо в накопителе, учитываются все вызовы приватного метода.
    private IntegralRange incoming(Parameter parameter) {
        if (!(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || !method.isPrivate() || method.getParameters().stream().anyMatch(Parameter::isVarArgs)
                || active.contains(method) || method.findCompilationUnit().isEmpty()) {
            return UNKNOWN;
        }
        Node unit = method.findCompilationUnit().get();
        String name = method.getNameAsString();
        if (unit.findFirst(MethodReferenceExpr.class, reference -> reference.getIdentifier().equals(name)).isPresent()) {
            return UNKNOWN;
        }
        int index = method.getParameters().indexOf(parameter);
        IntegralRange merged = null;
        for (MethodCallExpr call : unit.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals(name) || call.getArguments().size() != method.getParameters().size()) {
                continue;
            }
            IntegralRange part = evaluate(call.getArgument(index));
            merged = merged == null ? part : merged.union(part);
        }
        return merged == null ? UNKNOWN : merged;
    }

    private static IntegralRange convert(IntegralRange result, String type) {
        return switch (type) {
            case "Long", "long" -> result.cast("long");
            case "Integer", "int" -> result.cast("int");
            case "Short", "short" -> result.cast("short");
            case "Byte", "byte" -> result.cast("byte");
            case "Character", "char" -> result.cast("char");
            default -> UNKNOWN;
        };
    }
}
