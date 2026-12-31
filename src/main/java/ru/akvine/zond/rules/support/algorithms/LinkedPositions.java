package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.flow.IntegerFunctions;
import ru.akvine.zond.rules.flow.IntegralRange;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

import java.util.List;
import java.util.Set;

/** LinkedList идёт до позиции от ближайшего края. Стоимость зависит от расстояния до него. */
public final class LinkedPositions {
    private static final String LINKED = "LinkedList";
    private static final String OWNER = "java.util.LinkedList";
    private static final int UNKNOWN = Integer.MAX_VALUE;
    private static final Set<String> STRUCTURAL = Set.of("add", "remove", "clear", "addAll", "addFirst", "addLast",
            "poll", "pollFirst", "pollLast", "removeFirst", "removeLast", "push", "pop", "offer", "removeIf",
            "retainAll", "removeAll");

    private LinkedPositions() {
    }

    public static boolean expensive(MethodCallExpr access) {
        if (access.getScope().isEmpty() || !indexed(access)) {
            return false;
        }
        Node iteration = Loops.enclosingIteration(access).orElse(null);
        if (iteration == null || Loops.endsIteration(access) || IterationBounds.isSmallIteration(iteration)) {
            return false;
        }
        Expression scope = access.getScope().get();
        Expression position = access.getArgument(0);
        return linked(scope) && !IterationBounds.isSmallBound(distance(position, scope, false, 0))
                && !IterationBounds.isSmallBound(distance(position, scope, true, 0));
    }

    /** Проверяем индекс на каждой границе вызова. get(rows, rows.size() - 1) остаётся дешёвым. */
    public static boolean far(Expression index, Expression list, List<Expression> path) {
        return far(index, list, path, true);
    }

    public static boolean farFromTail(Expression index, Expression list, List<Expression> path) {
        return far(index, list, path, false);
    }

    public static boolean far(Expression index, Expression list, List<Expression> path, boolean checkStart) {
        Expression position = index;
        Expression receiver = list;
        for (int step = path.size(); step >= 0; step--) {
            if (checkStart && IterationBounds.isSmallBound(distance(position, receiver, false, 0))
                    || IterationBounds.isSmallBound(distance(position, receiver, true, 0))) {
                return false;
            }
            if (step == 0 || !(path.get(step - 1) instanceof MethodCallExpr call)) {
                break;
            }
            Expression actual = argument(position, call);
            if (actual == position) {
                break;
            }
            position = actual;
            receiver = argument(receiver, call);
        }
        return true;
    }

    public static Expression argument(Expression value, MethodCallExpr call) {
        if (LocalTypes.aliasRoot(value).orElse(null) instanceof Parameter parameter
                && parameter.getParentNode().orElse(null) instanceof MethodDeclaration method
                && method.getNameAsString().equals(call.getNameAsString()) && !parameter.isVarArgs()
                && !ConstantValues.isReassigned(parameter)) {
            int index = method.getParameters().indexOf(parameter);
            if (index >= 0 && index < call.getArguments().size()) {
                return call.getArgument(index);
            }
        }
        return value;
    }

    public static boolean indexed(MethodCallExpr access) {
        int arguments = access.getArguments().size();
        return switch (access.getNameAsString()) {
            case "get", "listIterator" -> arguments == 1;
            case "add", "set" -> arguments == 2;
            case "remove" -> arguments == 1 && LocalTypes.typeOf(access.getArgument(0))
                    .filter(type -> type.equals("int") || type.equals("short") || type.equals("byte")).isPresent();
            default -> false;
        };
    }

    private static boolean linked(Expression source) {
        Expression value = LocalTypes.initialExpression(source);
        if (value instanceof ObjectCreationExpr creation) {
            return creation.getType().getNameAsString().equals(LINKED)
                    && creation.getAnonymousClassBody().isEmpty() && LibraryTypes.compatible(value, LINKED, OWNER);
        }
        String type = LocalTypes.typeOf(value).orElse("");
        if (type.equals(LINKED)) {
            return LibraryTypes.compatible(value, LINKED, OWNER) && LibraryTypes.matches(value, Set.of(LINKED));
        }
        if (!type.equals("List") || !(value instanceof NameExpr name)
                || LocalTypes.findDeclaration(value).filter(VariableDeclarator.class::isInstance)
                .filter(ConstantValues::isReassigned).isEmpty()) {
            return false;
        }
        Node method = Nodes.enclosingCallable(name).orElse(null);
        if (method == null) {
            return false;
        }
        Set<Node> writes = ReachingDefinitions.of(method).definitionsOf(name).orElse(Set.of());
        if (writes.size() != 1) {
            return false;
        }
        Node write = writes.iterator().next();
        Expression assigned = write instanceof AssignExpr assignment ? assignment.getValue()
                : write instanceof VariableDeclarator variable ? variable.getInitializer().orElse(null) : null;
        return assigned != null && LocalTypes.initialExpression(assigned) instanceof ObjectCreationExpr concrete
                && concrete.getType().getNameAsString().equals(LINKED) && concrete.getAnonymousClassBody().isEmpty()
                && LibraryTypes.compatible(concrete, LINKED, OWNER);
    }

    private static long distance(Expression input, Expression list, boolean fromEnd, int depth) {
        if (depth > 8) {
            return UNKNOWN;
        }
        Expression index = LocalTypes.initialExpression(input);
        if (!fromEnd && SearchInput.literal(index) instanceof Long offset) {
            return offset >= 0 && offset <= Integer.MAX_VALUE ? offset : UNKNOWN;
        }
        if (index instanceof MethodCallExpr call) {
            IntegralRange range = fromEnd ? null : IntegerFunctions.range(call);
            if (range != null && range.min() >= 0) {
                return range.max();
            }
            if (fromEnd && call.getNameAsString().equals("size") && call.getArguments().isEmpty()
                    && call.getScope().filter(scope -> SearchInput.same(scope, list)).isPresent()
                    && (index == Nodes.unwrap(input) || stableSize(call, list, input))) {
                return 0;
            }
            if (call.getArguments().size() == 2 && call.getNameAsString().equals(fromEnd ? "max" : "min")
                    && LibrarySymbols.qualified(call, "java.lang.Math")) {
                return Math.min(distance(call.getArgument(0), list, fromEnd, depth + 1),
                        distance(call.getArgument(1), list, fromEnd, depth + 1));
            }
            return UNKNOWN;
        }
        if (!(index instanceof BinaryExpr binary)) {
            return UNKNOWN;
        }
        if (fromEnd && binary.getOperator() == BinaryExpr.Operator.MINUS) {
            return distance(binary.getLeft(), list, true, depth + 1)
                    + distance(binary.getRight(), list, false, depth + 1);
        }
        if (!fromEnd && binary.getOperator() == BinaryExpr.Operator.PLUS) {
            return distance(binary.getLeft(), list, false, depth + 1)
                    + distance(binary.getRight(), list, false, depth + 1);
        }
        if (!fromEnd && SearchInput.literal(binary.getRight()) instanceof Long bound && bound > 0) {
            return switch (binary.getOperator()) {
                case REMAINDER -> bound - 1;
                case BINARY_AND -> bound;
                default -> UNKNOWN;
            };
        }
        return UNKNOWN;
    }

    private static boolean stableSize(MethodCallExpr size, Expression list, Expression use) {
        Node method = Nodes.enclosingCallable(use).orElse(null);
        return method != null && size.getBegin().isPresent() && method.findFirst(MethodCallExpr.class, call ->
                STRUCTURAL.contains(call.getNameAsString())
                        && call.getBegin().filter(point -> point.isAfter(size.getBegin().get())).isPresent()
                        && call.getScope().filter(receiver -> SearchInput.same(list, receiver)).isPresent()).isEmpty();
    }
}
