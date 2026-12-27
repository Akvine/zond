package ru.akvine.zond.rules.support.money;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.SimpleName;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectWords;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.ShiftBounds;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** MIN_VALUE для float и double — положительный порог, а не нижняя граница знакового диапазона. */
public final class FloatingBounds {
    public record Limit(String type, boolean lower) {
    }

    public record Branch(IfStmt test, Expression amount, Limit limit) {
    }

    private FloatingBounds() {
    }

    public static void inspect(Review scan) {
        Set<String> words = ProjectWords.of(scan.context().sources());
        if (!words.contains("MIN_VALUE") || !words.contains("MAX_VALUE")) {
            return;
        }
        scan.calls("clamp").filter(call -> call.getArguments().size() == 3 && LibrarySymbols.on(call, "java.lang.Math"))
                .forEach(call -> {
                    Limit low = limit(call.getArgument(1));
                    Limit high = limit(call.getArgument(2));
                    Expression amount = call.getArgument(0);
                    if (low != null && high != null && low.lower() && !high.lower() && low.type().equals(high.type())
                            && !positive(amount, amount) && Nodes.enclosingCallable(call)
                            .filter(scope -> ConstantValues.isUnreachable(call, scope)).isEmpty()) {
                        scan.report(call.getArgument(1), advice(low.type()));
                    }
                });
        scan.context().sources().forEach(file -> {
            if (file.nodesOf(SimpleName.class).stream()
                    .noneMatch(name -> name.getIdentifier().equals("MIN_VALUE"))) {
                return;
            }
            file.nodesOf(MethodDeclaration.class).forEach(method -> branches(scan, method));
        });
    }

    private static void branches(Review scan, MethodDeclaration method) {
        List<Branch> bounds = new ArrayList<>();
        for (IfStmt statement : method.findAll(IfStmt.class)) {
            if (Nodes.isInNestedScope(statement, method)
                    || !(Nodes.unwrap(statement.getCondition()) instanceof BinaryExpr relation)) {
                continue;
            }
            Branch branch = comparison(statement, relation);
            if (branch != null && !ConstantValues.isUnreachable(statement, method)) {
                bounds.add(branch);
            }
        }
        ValueOrigins origins = new ValueOrigins(method);
        for (Branch lower : bounds) {
            if (!lower.limit().lower() || positive(lower.amount(), lower.test().getCondition())) {
                continue;
            }
            if (bounds.stream().anyMatch(upper -> !upper.limit().lower()
                    && lower.limit().type().equals(upper.limit().type())
                    && origins.same(lower.amount(), upper.amount()))) {
                scan.report(lower.test().getCondition(), advice(lower.limit().type()));
            }
        }
    }

    private static Branch comparison(IfStmt test, BinaryExpr relation) {
        Expression left = Nodes.unwrap(relation.getLeft());
        Expression right = Nodes.unwrap(relation.getRight());
        Operator operator = relation.getOperator();
        if (left instanceof MethodCallExpr call && Evidence.named(call, "compareTo")
                && call.getScope().isPresent() && call.getArguments().size() == 1 && ValueOrigins.number(right) == 0) {
            left = call.getScope().orElseThrow();
            right = call.getArgument(0);
        }
        Limit bound = limit(right);
        Expression amount = left;
        if (bound == null) {
            bound = limit(left);
            amount = right;
            operator = ShiftBounds.reverse(operator);
        }
        if (bound == null || bound.lower() && operator != Operator.LESS && operator != Operator.LESS_EQUALS
                || !bound.lower() && operator != Operator.GREATER && operator != Operator.GREATER_EQUALS) {
            return null;
        }
        // Одно сравнение на положительность или порог исчезающе малой величины доказательством не служит.
        Limit expected = bound;
        boolean returnsBoundary = test.getThenStmt().findAll(ReturnStmt.class).stream()
                .flatMap(exit -> exit.getExpression().stream()).anyMatch(result -> expected.equals(limit(result)));
        return returnsBoundary ? new Branch(test, amount, bound) : null;
    }

    private static Limit limit(Expression expression) {
        Expression value = DecimalValues.source(expression);
        if (value instanceof MethodCallExpr call && Evidence.named(call, "valueOf") && call.getArguments().size() == 1
                && LibrarySymbols.on(call, "java.math.BigDecimal")) {
            value = DecimalValues.source(call.getArgument(0));
        }
        String name = LibrarySymbols.constantName(value);
        if (!name.equals("MIN_VALUE") && !name.equals("MAX_VALUE")) {
            return null;
        }
        for (String type : List.of("Float", "Double")) {
            if (LibrarySymbols.constantOwner(value, "java.lang." + type)) {
                return new Limit(type, name.equals("MIN_VALUE"));
            }
        }
        return null;
    }

    private static boolean positive(Expression amount, Expression site) {
        if (ConstantValues.evaluate(amount).orElse(null) instanceof Number number && number.doubleValue() > 0) {
            return true;
        }
        return Guards.guardedByBranch(site, (guard, truth) -> {
            if (!(guard instanceof BinaryExpr comparison)) {
                return false;
            }
            boolean first = Evidence.same(comparison.getLeft(), amount);
            if (!first && !Evidence.same(comparison.getRight(), amount)) {
                return false;
            }
            Expression point = first ? comparison.getRight() : comparison.getLeft();
            if (!(ConstantValues.evaluate(point).orElse(null) instanceof Number number) || number.doubleValue() < 0) {
                return false;
            }
            Operator op = first ? comparison.getOperator() : ShiftBounds.reverse(comparison.getOperator());
            Operator effective = truth ? op : ShiftBounds.negate(op);
            return effective == Operator.GREATER || effective == Operator.GREATER_EQUALS;
        });
    }

    private static String advice(String type) {
        return type + ".MIN_VALUE положителен. При двустороннем ограничении отрицательное число и ноль "
                + "сменят знак. Для полного конечного диапазона нижняя граница равна -" + type + ".MAX_VALUE";
    }
}
