package ru.akvine.zond.rules.support.money;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Set;

public final class EqualPayouts {
    private static final Set<String> LISTS = Set.of("ArrayList", "LinkedList");

    private EqualPayouts() {
    }

    public static void inspect(Review scan) {
        scan.calls("divide").filter(call -> call.getScope().isPresent() && call.getArguments().size() == 3)
                .forEach(call -> check(scan, call));
    }

    private static void check(Review scan, MethodCallExpr call) {
        RoundingMode rounding = DecimalValues.rounding(call.getArgument(2));
        if (rounding == null || rounding == RoundingMode.UNNECESSARY) {
            return;
        }
        BigDecimal total = DecimalValues.amount(call.getScope().orElseThrow());
        BigDecimal divisor = DecimalValues.amount(call.getArgument(0));
        Integer scale = DecimalValues.scale(call.getArgument(1));
        if (total == null || divisor == null || scale == null || divisor.stripTrailingZeros().scale() > 0
                || divisor.compareTo(BigDecimal.ONE) <= 0 || divisor.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
            return;
        }
        BigDecimal paid = total.divide(divisor, scale, rounding).multiply(divisor);
        if (paid.compareTo(total) == 0) {
            return;
        }
        MethodDeclaration owner = Evidence.method(call).orElse(null);
        int count = divisor.intValueExact();
        if (owner == null || ConstantValues.isUnreachable(call, owner) || compensates(owner, call)) {
            return;
        }
        if (copies(owner, call, count) || owner.findAll(ForStmt.class).stream()
                .anyMatch(loop -> loopPays(loop, call, owner, count))) {
            scan.report(call, "Сумма " + count + " одинаковых частей равна " + paid + " при исходном значении "
                    + total + ". Проверьте распределение остатка " + total.subtract(paid));
        }
    }

    private static boolean compensates(MethodDeclaration method, MethodCallExpr share) {
        Expression amount = share.getScope().orElseThrow();
        ValueOrigins origins = new ValueOrigins(method);
        return Evidence.inside(method).anyMatch(call -> Evidence.named(call, "subtract", "remainder", "divideAndRemainder")
                && call.getScope().filter(scope -> origins.same(scope, amount)).isPresent()
                && !ConstantValues.isUnreachable(call, method) && !Branches.areExclusive(share, call));
    }

    private static boolean copies(MethodDeclaration owner, MethodCallExpr share, int count) {
        return Evidence.inside(owner).anyMatch(call -> Evidence.named(call, "nCopies")
                && call.getArguments().size() == 2 && LibrarySymbols.on(call, "java.util.Collections")
                && DecimalValues.primitive(call.getArgument(0)) instanceof Long size && size == count
                && LocalTypes.initialExpression(call.getArgument(1)) == share
                && !ConstantValues.isUnreachable(call, owner) && !Evidence.discarded(call)
                && !(ValueOrigins.parent(call) instanceof ObjectCreationExpr));
    }

    private static boolean loopPays(ForStmt loop, MethodCallExpr share, MethodDeclaration method, int count) {
        if (!Evidence.before(share, loop) || Nodes.isInNestedScope(loop, method)
                || ConstantValues.isUnreachable(loop, method) || !fixedCount(loop, count)) {
            return false;
        }
        return Evidence.inside(loop.getBody()).anyMatch(call ->
                call.getArguments().stream().anyMatch(arg -> LocalTypes.initialExpression(arg) == share)
                        && !Branches.isConditionalWithin(call, loop.getBody())
                        && (Evidence.named(call, "pay", "transfer", "credit", "distribute")
                        || accumulatedList(call, method)));
    }

    private static boolean fixedCount(ForStmt loop, int count) {
        if (loop.getInitialization().size() != 1 || loop.getUpdate().size() != 1
                || !(loop.getUpdate().get(0) instanceof UnaryExpr update)
                || update.getOperator() != UnaryExpr.Operator.POSTFIX_INCREMENT
                && update.getOperator() != UnaryExpr.Operator.PREFIX_INCREMENT
                || !(loop.getCompare().orElse(null) instanceof BinaryExpr check)
                || check.getOperator() != BinaryExpr.Operator.LESS
                || !(DecimalValues.primitive(check.getRight()) instanceof Long end) || end != count) {
            return false;
        }
        VariableDeclarator counter = loop.getInitialization().get(0).findFirst(VariableDeclarator.class).orElse(null);
        return counter != null && counter.getInitializer().filter(expr -> ValueOrigins.number(expr) == 0).isPresent()
                && LocalTypes.findDeclaration(update.getExpression()).orElse(null) == counter
                && LocalTypes.findDeclaration(check.getLeft()).orElse(null) == counter
                && loop.getBody().findFirst(BreakStmt.class).isEmpty()
                && loop.getBody().findFirst(ContinueStmt.class).isEmpty()
                && loop.getBody().findFirst(ReturnStmt.class).isEmpty()
                && loop.getBody().findFirst(ThrowStmt.class).isEmpty()
                && loop.getBody().findAll(AssignExpr.class).stream()
                .noneMatch(assign -> LocalTypes.findDeclaration(assign.getTarget()).orElse(null) == counter)
                && loop.getBody().findAll(UnaryExpr.class).stream()
                .noneMatch(expr -> LocalTypes.findDeclaration(expr.getExpression()).orElse(null) == counter);
    }

    private static boolean accumulatedList(MethodCallExpr add, MethodDeclaration owner) {
        if (!Evidence.named(add, "add") || add.getArguments().size() != 1 || add.getScope().isEmpty()) {
            return false;
        }
        VariableDeclarator variable = LocalTypes.stableLocal(add.getScope().orElseThrow()).orElse(null);
        if (variable == null || !(variable.getInitializer().orElse(null) instanceof ObjectCreationExpr creation)
                || !LISTS.contains(creation.getType().getNameAsString()) || !creation.getArguments().isEmpty()
                || !LibraryTypes.compatible(creation, creation.getType().getNameAsString(),
                "java.util." + creation.getType().getNameAsString())) {
            return false;
        }
        boolean consumed = false;
        for (NameExpr use : owner.findAll(NameExpr.class)) {
            if (LocalTypes.findDeclaration(use).orElse(null) != variable || use == add.getScope().orElseThrow()) {
                continue;
            }
            if (ValueOrigins.parent(use) instanceof ReturnStmt && Evidence.before(add, use)) {
                consumed = true;
            } else if (ValueOrigins.parent(use) instanceof MethodCallExpr reader && Evidence.named(reader, "stream")
                    && Evidence.before(add, use) && reader.getScope().orElse(null) == use) {
                consumed = true;
            } else {
                // Другой код может добавить остаток к одной из выплат или заменить её.
                return false;
            }
        }
        return consumed;
    }
}
