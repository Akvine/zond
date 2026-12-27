package ru.akvine.zond.rules.support.io;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValueOrigins;

public final class NioTransfers {
    private NioTransfers() {
    }

    public static void writes(Review scan) {
        scan.calls("write").filter(call -> call.getArguments().size() == 1 && Evidence.discarded(call))
                .filter(IoTypes::channel).filter(call -> !TestClasses.isInside(call))
                .forEach(call -> Evidence.method(call).filter(method -> !ConstantValues.isUnreachable(call, method))
                        .filter(method -> !checksRemainder(call, method)).ifPresent(method ->
                                scan.report(call, "write может записать часть буфера. Проверьте hasRemaining() "
                                        + "и обработайте отсутствие прогресса у неблокирующего канала")));
    }

    public static void transfers(Review scan) {
        scan.calls("transferTo", "transferFrom")
                .filter(call -> call.getArguments().size() == 3 && Evidence.discarded(call)
                        && "FileChannel".equals(Evidence.receiverType(call)) && IoTypes.channel(call))
                .filter(call -> !TestClasses.isInside(call))
                .filter(call -> ValueOrigins.number(call.getArgument(Evidence.named(call, "transferTo") ? 1 : 2)) != 0)
                .forEach(call -> Evidence.method(call).filter(method -> !ConstantValues.isUnreachable(call, method))
                        .filter(method -> !checksPosition(call, method)).ifPresent(method ->
                                scan.report(call, "Используйте фактическое число байтов, возвращённое "
                                        + call.getNameAsString() + ". Для полной передачи учитывайте нулевой прогресс")));
    }

    private static boolean checksRemainder(MethodCallExpr write, MethodDeclaration method) {
        ValueOrigins values = new ValueOrigins(method);
        Expression buffer = write.getArgument(0);
        for (MethodCallExpr check : method.findAll(MethodCallExpr.class)) {
            if (Evidence.named(check, "hasRemaining", "remaining") && !Evidence.discarded(check)
                    && check.getScope().filter(scope -> values.same(buffer, scope)).isPresent()
                    && (checkedLater(write, check, method) || controlsLoop(check, write))) {
                return true;
            }
        }
        return method.findAll(ReturnStmt.class).stream().anyMatch(exit -> Evidence.before(write, exit)
                && exit.getExpression().filter(value -> values.same(value, buffer)).isPresent());
    }

    private static boolean controlsLoop(MethodCallExpr check, MethodCallExpr write) {
        Node loop = Nodes.enclosingLoop(write).orElse(null);
        Expression test = condition(loop);
        return test != null && (test == check || Nodes.isInside(check, test));
    }

    public static Expression condition(Node loop) {
        if (loop instanceof WhileStmt repeated) {
            return repeated.getCondition();
        }
        if (loop instanceof ForStmt counted) {
            return counted.getCompare().orElse(null);
        }
        if (loop instanceof DoStmt repeated) {
            return repeated.getCondition();
        }
        return null;
    }

    private static boolean checksPosition(MethodCallExpr transfer, MethodDeclaration method) {
        ValueOrigins values = new ValueOrigins(method);
        boolean to = Evidence.named(transfer, "transferTo");
        Expression other = transfer.getArgument(to ? 2 : 0);
        return method.findAll(MethodCallExpr.class).stream().anyMatch(check ->
                check.getArguments().isEmpty() && (!to && Evidence.named(check, "size")
                        && Evidence.sameReceiver(transfer, check)
                        || (Evidence.named(check, "position") || to && Evidence.named(check, "size"))
                        && check.getScope().filter(scope -> values.same(other, scope)).isPresent())
                        && !Evidence.discarded(check) && checkedLater(transfer, check, method));
    }

    private static boolean checkedLater(MethodCallExpr write, MethodCallExpr check, MethodDeclaration method) {
        return Evidence.before(write, check) && !Branches.guardedBeforeOnNormalPath(check, write)
                && !ConstantValues.isUnreachable(check, method);
    }
}
