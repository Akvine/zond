package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.TraversalSource;

import java.util.Set;

/** Доказательство уникальности распространяется на сами элементы, но не на их произвольные проекции. */
public final class DistinctKeys {
    private static final Set<String> SETS = Set.of("HashSet", "LinkedHashSet", "EnumSet", "CopyOnWriteArraySet");
    private static final Set<String> PRESERVING = Set.of("filter", "skip", "limit", "takeWhile", "dropWhile",
            "unordered", "sorted", "sequential", "boxed");
    private static final Set<String> INT_TYPES = Set.of("int", "Integer", "short", "Short", "byte", "Byte", "char");

    private DistinctKeys() {
    }

    public static boolean iterated(Node loop, Expression key) {
        Node source = LocalTypes.aliasRoot(key).orElse(null);
        if (source == null) {
            return false;
        }
        if (loop instanceof ForStmt counter) {
            return counter(counter, source);
        }
        if (ConstantValues.isReassigned(source)) {
            return false;
        }
        if (loop instanceof ForEachStmt each) {
            return each.getVariable().getVariable(0) == source && set(each.getIterable());
        }
        return loop instanceof LambdaExpr action && action.getParameters().size() == 1
                && action.getParameter(0) == source && action.getParentNode().orElse(null) instanceof MethodCallExpr call
                && (call.getNameAsString().equals("forEach") || call.getNameAsString().equals("forEachOrdered"))
                && call.getScope().filter(DistinctKeys::series).isPresent();
    }

    public static boolean series(Expression value) {
        Expression current = value;
        for (int step = 0; step < 16; step++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr operation)) {
                break;
            }
            String name = operation.getNameAsString();
            if ((name.equals("range") || name.equals("rangeClosed")) && operation.getArguments().size() == 2) {
                return LibrarySymbols.on(operation, "java.util.stream.IntStream")
                        || LibrarySymbols.on(operation, "java.util.stream.LongStream");
            }
            if (operation.getScope().isEmpty()) {
                break;
            }
            Expression input = operation.getScope().orElseThrow();
            if (name.equals("distinct") && operation.getArguments().isEmpty() && IterationBounds.isStream(input)) {
                return true;
            }
            if (name.equals("stream") && operation.getArguments().isEmpty()) {
                return set(input);
            }
            if (!PRESERVING.contains(name)) {
                break;
            }
            current = input;
        }
        return set(current);
    }

    public static boolean set(Expression expression) {
        Expression base = LocalTypes.initialExpression(expression);
        if (base instanceof MethodCallExpr factory && factory.getNameAsString().equals("of")
                && LibrarySymbols.on(factory, "java.util.Set")) {
            return true;
        }
        Type type = TraversalSource.runtimeType(expression, base);
        return type != null && LinearSources.libraryType(type, SETS);
    }

    /** Строгая верхняя граница того же разряда исключает оборот счётчика через MAX_VALUE. */
    public static boolean counter(ForStmt loop, Node source) {
        if (!(source instanceof VariableDeclarator variable) || loop.getInitialization().size() != 1
                || !(loop.getInitialization().get(0) instanceof VariableDeclarationExpr init)
                || init.getVariables().size() != 1 || init.getVariable(0) != variable
                || loop.getUpdate().size() != 1 || !(loop.getUpdate().get(0) instanceof UnaryExpr update)
                || !(loop.getCompare().orElse(null) instanceof BinaryExpr test)
                || LocalTypes.findDeclaration(update.getExpression()).orElse(null) != source
                || LocalTypes.findDeclaration(test.getLeft()).orElse(null) != source) {
            return false;
        }
        String type = variable.getTypeAsString();
        if (!type.equals("int") && !type.equals("long")) {
            return false;
        }
        if (loop.getBody().findFirst(AssignExpr.class, write -> test.getLeft().equals(write.getTarget())).isPresent()
                || loop.getBody().findFirst(UnaryExpr.class, change -> test.getLeft().equals(change.getExpression())).isPresent()) {
            return false;
        }
        Expression end = test.getRight();
        return switch (update.getOperator()) {
            case POSTFIX_INCREMENT, PREFIX_INCREMENT -> test.getOperator() == BinaryExpr.Operator.LESS
                    && (LocalTypes.typeOf(end).filter(name -> INT_TYPES.contains(name)
                            || type.equals("long") && (name.equals("long") || name.equals("Long"))).isPresent()
                    || end instanceof MethodCallExpr size && size.getNameAsString().equals("size")
                            && size.getArguments().isEmpty() && size.getScope().filter(LinearSources::isCollection).isPresent());
            case POSTFIX_DECREMENT, PREFIX_DECREMENT -> (test.getOperator() == BinaryExpr.Operator.GREATER
                    || test.getOperator() == BinaryExpr.Operator.GREATER_EQUALS) && IterationBounds.nonNegative(end) >= 0;
            default -> false;
        };
    }
}
