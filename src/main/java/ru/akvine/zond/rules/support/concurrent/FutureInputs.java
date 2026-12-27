package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Снимок элементов массовой операции. Размер массива, переданного toArray, не задаёт размер коллекции. */
public final class FutureInputs {
    private static final String COMPLETABLE = "java.util.concurrent.CompletableFuture";
    private static final Set<String> READS = Set.of("size", "get", "isEmpty", "contains", "toArray", "indexOf");
    private static final int MAX_ELEMENTS = 128;

    private FutureInputs() {
    }

    public static boolean factory(MethodCallExpr call) {
        if (call.getScope().isPresent()) {
            return MethodCalls.isStaticCallOn(call, COMPLETABLE);
        }
        String method = call.getNameAsString();
        return call.findCompilationUnit().filter(unit -> unit.getImports().stream()
                        .filter(item -> item.isStatic())
                        .anyMatch(item -> item.isAsterisk() && item.getNameAsString().equals(COMPLETABLE)
                                || item.getNameAsString().equals(COMPLETABLE + "." + method)))
                .filter(unit -> unit.findFirst(MethodDeclaration.class, member -> member.getNameAsString().equals(method)).isEmpty())
                .isPresent();
    }

    public static Optional<List<Expression>> arguments(MethodCallExpr call) {
        if (call.getArguments().size() > MAX_ELEMENTS) {
            return Optional.empty();
        }
        if (call.getArguments().size() != 1) {
            return Optional.of(List.copyOf(call.getArguments()));
        }
        Expression task = Nodes.unwrap(call.getArgument(0));
        Expression origin = LocalTypes.initialExpression(task);
        if (origin instanceof MethodCallExpr conversion && Evidence.named(conversion, "toArray")
                && conversion.getScope().isPresent()) {
            if (!safeTarget(conversion)) {
                return Optional.empty();
            }
            return elements(conversion.getScope().get(), conversion);
        }
        if (origin.isArrayCreationExpr() || origin.isArrayInitializerExpr()) {
            return elements(task, call);
        }
        if (LibraryTypes.declared(task).filter(Type::isArrayType).isPresent()) {
            return Optional.empty();
        }
        return Optional.of(List.of(task));
    }

    private static boolean safeTarget(MethodCallExpr conversion) {
        if (conversion.getArguments().size() != 1) {
            return false;
        }
        Expression allocation = Nodes.unwrap(conversion.getArgument(0));
        return allocation.isMethodReferenceExpr() || zeroLength(allocation);
    }

    public static Optional<List<Expression>> elements(Expression reference, MethodCallExpr point) {
        Expression source = LocalTypes.initialExpression(reference);
        Optional<List<Expression>> initial = initial(source);
        if (initial.isEmpty() || initial.get().size() > MAX_ELEMENTS) {
            return Optional.empty();
        }
        if (source == reference || immutable(source)) {
            return initial;
        }
        Node declared = LocalTypes.aliasRoot(reference).orElse(null);
        if (!(declared instanceof VariableDeclarator variable)) {
            return Optional.empty();
        }
        BlockStmt block = variable.findAncestor(BlockStmt.class).orElse(null);
        if (block == null || !Nodes.isInside(point, block)) {
            return Optional.empty();
        }
        List<Expression> values = new ArrayList<>(initial.get());
        for (Statement statement : block.getStatements()) {
            if (Nodes.isInside(point, statement)) {
                return Optional.of(List.copyOf(values));
            }
            if (!Evidence.before(variable, statement)) {
                continue;
            }
            if (!apply(statement, declared, values) || values.size() > MAX_ELEMENTS) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private static boolean apply(Statement statement, Node declared, List<Expression> values) {
        if (statement.isExpressionStmt()) {
            Expression action = statement.asExpressionStmt().getExpression();
            if (action instanceof MethodCallExpr call && call.getScope().filter(scope -> same(scope, declared)).isPresent()) {
                if (Evidence.named(call, "add") && call.getArguments().size() == 1) {
                    values.add(call.getArgument(0));
                    return true;
                }
                if (Evidence.named(call, "clear")) {
                    values.clear();
                    return true;
                }
                return READS.contains(call.getNameAsString());
            }
            if (action instanceof AssignExpr change && change.getTarget() instanceof ArrayAccessExpr location
                    && same(location.getName(), declared)) {
                long index = number(location.getIndex());
                if (index >= 0 && index < values.size() && change.getOperator() == AssignExpr.Operator.ASSIGN) {
                    values.set((int) index, change.getValue());
                    return true;
                }
                return false;
            }
        }
        return statement.findFirst(NameExpr.class, name -> same(name, declared)
                && name.getParentNode().filter(VariableDeclarator.class::isInstance).isEmpty()).isEmpty();
    }

    private static boolean same(Expression expression, Node declared) {
        return LocalTypes.aliasRoot(Nodes.unwrap(expression)).orElse(null) == declared;
    }

    private static Optional<List<Expression>> initial(Expression input) {
        if (input instanceof ArrayCreationExpr array && array.getInitializer().isPresent()) {
            return Optional.of(List.copyOf(array.getInitializer().get().getValues()));
        }
        if (input instanceof ArrayInitializerExpr array) {
            return Optional.of(List.copyOf(array.getValues()));
        }
        if (zeroLength(input)) {
            return Optional.of(List.of());
        }
        if (input instanceof MethodCallExpr call && (immutable(call)
                || Evidence.named(call, "asList") && MethodCalls.isStaticCallOn(call, "java.util.Arrays"))) {
            if (call.getArguments().size() == 1 && LibraryTypes.declared(call.getArgument(0)).filter(Type::isArrayType).isPresent()) {
                return Optional.empty();
            }
            return Optional.of(List.copyOf(call.getArguments()));
        }
        if (input instanceof ObjectCreationExpr create && create.getArguments().isEmpty()
                && (LibraryTypes.isType(create.getType(), "java.util.ArrayList")
                || LibraryTypes.isType(create.getType(), "java.util.LinkedList"))) {
            return Optional.of(List.of());
        }
        return Optional.empty();
    }

    private static boolean immutable(Expression input) {
        if (!(input instanceof MethodCallExpr call)) {
            return false;
        }
        return Evidence.named(call, "of") && (MethodCalls.isStaticCallOn(call, "java.util.List")
                || MethodCalls.isStaticCallOn(call, "java.util.Set"))
                || Evidence.named(call, "emptyList", "emptySet", "singleton", "singletonList")
                && MethodCalls.isStaticCallOn(call, "java.util.Collections");
    }

    private static boolean zeroLength(Expression input) {
        return input instanceof ArrayCreationExpr array && array.getLevels().size() == 1
                && array.getLevels().get(0).getDimension().filter(size -> number(size) == 0).isPresent();
    }

    private static long number(Expression expression) {
        return ConstantValues.evaluate(expression).filter(Number.class::isInstance)
                .map(Number.class::cast).map(Number::longValue).orElse(-1L);
    }
}
