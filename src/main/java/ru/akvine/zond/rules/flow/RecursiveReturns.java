package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import java.util.function.Function;
import ru.akvine.zond.rules.support.Nodes;

/**
 * На подграфе хвостовых вызовов распространяем множества результатов до неподвижной точки.
 * Пустое множество не доказывает невозврат. Неизвестная альтернатива даёт верхний элемент.
 */
final class RecursiveReturns {
    private record Equation(Set<Long> constants, Set<MethodDeclaration> calls, Set<MethodDeclaration> unchanged) {}

    public static FlowValue solve(
            MethodDeclaration start, Function<MethodCallExpr, Optional<MethodDeclaration>> lookup) {
        String type = start.getTypeAsString();
        if (!Set.of("int", "long", "boolean").contains(type)) {
            return null;
        }
        Map<MethodDeclaration, Equation> graph = new IdentityHashMap<>();
        ArrayDeque<MethodDeclaration> work = new ArrayDeque<MethodDeclaration>();
        work.add(start);
        while (!work.isEmpty()) {
            MethodDeclaration method = work.removeFirst();
            if (graph.containsKey(method)) {
                continue;
            }
            if (graph.size() >= 24
                    || !method.getTypeAsString().equals(type)
                    || method.getBody().isEmpty()) {
                return null;
            }
            if (method.getParameters().size() != 1
                    || !Set.of("int", "long").contains(method.getParameter(0).getTypeAsString())) {
                return null;
            }
            Equation eq = new Equation(
                    new HashSet<>(),
                    Collections.newSetFromMap(new IdentityHashMap<>()),
                    Collections.newSetFromMap(new IdentityHashMap<>()));
            graph.put(method, eq);
            String param = method.getParameter(0).getNameAsString();
            boolean positive = false;
            for (Statement s : method.getBody().get().getStatements()) {
                if (s instanceof IfStmt guard && returned(guard.getThenStmt()) != null) {
                    if (!read(returned(guard.getThenStmt()), eq, lookup, param, positive)) {
                        return null;
                    }
                    positive |= baseCase(guard.getCondition(), param);
                    if (guard.getElseStmt().isPresent()) {
                        Expression other = returned(guard.getElseStmt().get());
                        if (other == null || !read(other, eq, lookup, param, positive)) {
                            return null;
                        }
                    }
                } else if (s instanceof ReturnStmt ret && ret.getExpression().isPresent()) {
                    if (!read(ret.getExpression().get(), eq, lookup, param, positive)) {
                        return null;
                    }
                } else {
                    return null;
                }
            }
            work.addAll(eq.calls);
        }
        // В каждом цикле должен быть шаг n-1 под условием n>0. Цикл из одних
        // передач n не имеет доказанного выхода, даже если в графе есть константа.
        Set<MethodDeclaration> remaining = Collections.newSetFromMap(new IdentityHashMap<>());
        remaining.addAll(graph.keySet());
        while (!remaining.isEmpty()) {
            if (!remaining.removeIf(m -> Collections.disjoint(graph.get(m).unchanged, remaining))) {
                return null;
            }
        }
        boolean changed;
        do {
            changed = false;
            for (Equation eq : graph.values()) {
                for (MethodDeclaration callee : eq.calls) {
                    changed |= eq.constants.addAll(graph.get(callee).constants);
                }
                if (eq.constants.size() > 16) {
                    return null;
                }
            }
        } while (changed);
        FlowValue joined = null;
        for (long number : graph.get(start).constants) {
            FlowValue value = FlowValue.number(IntegralRange.constant(number, type.equals("long")));
            joined = joined == null ? value : joined.join(value);
        }
        return joined;
    }

    private static Expression returned(Statement s) {
        if (s instanceof BlockStmt block && block.getStatements().size() == 1) {
            s = block.getStatement(0);
        }
        return s instanceof ReturnStmt ret ? ret.getExpression().orElse(null) : null;
    }

    private static boolean baseCase(Expression raw, String parameter) {
        if (!(Nodes.unwrap(raw) instanceof BinaryExpr test)
                || !test.getLeft().toString().equals(parameter)) {
            return false;
        }
        String right = test.getRight().toString();
        return switch (test.getOperator()) {
            case LESS_EQUALS -> right.equals("0");
            case LESS -> right.equals("1");
            default -> false;
        };
    }

    private static boolean read(
            Expression raw,
            Equation eq,
            Function<MethodCallExpr, Optional<MethodDeclaration>> lookup,
            String parameter,
            boolean positive) {
        Expression expr = Nodes.unwrap(raw);
        if (expr instanceof ConditionalExpr c) {
            return read(c.getThenExpr(), eq, lookup, parameter, positive)
                    && read(c.getElseExpr(), eq, lookup, parameter, positive || baseCase(c.getCondition(), parameter));
        }
        if (expr instanceof MethodCallExpr call) {
            Optional<MethodDeclaration> method = lookup.apply(call);
            if (method.isEmpty() || call.getArguments().size() != 1) {
                return false;
            }
            Expression arg = Nodes.unwrap(call.getArgument(0));
            if (arg.toString().equals(parameter)) {
                eq.unchanged.add(method.get());
            } else if (!positive
                    || !(arg instanceof BinaryExpr b)
                    || b.getOperator() != BinaryExpr.Operator.MINUS
                    || !b.getLeft().toString().equals(parameter)
                    || !b.getRight().isIntegerLiteralExpr()
                    || b.getRight().asIntegerLiteralExpr().asNumber().intValue() <= 0) {
                return false;
            }
            eq.calls.add(method.get());
            return true;
        }
        if (expr instanceof BooleanLiteralExpr b) {
            eq.constants.add(b.getValue() ? 1L : 0L);
        } else if (expr instanceof IntegerLiteralExpr i) {
            eq.constants.add((long) i.asNumber().intValue());
        } else if (expr instanceof LongLiteralExpr l) {
            eq.constants.add(l.asNumber().longValue());
        } else {
            return false;
        }
        return true;
    }
}
