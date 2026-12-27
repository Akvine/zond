package ru.akvine.zond.rules.support.cache;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.util.List;
import java.util.function.BooleanSupplier;

public final class CacheRollbacks {
    private CacheRollbacks() {
    }

    public static void inspect(Review scan, BooleanSupplier transactionSurroundsCache) {
        Boolean transactional = null;
        for (CacheOperations.Operation op : CacheOperations.of(scan).all()) {
            MethodDeclaration method = op.method();
            if (!op.kind().equals(CacheOperations.PUT) || !op.active() || op.conditional()
                    || method.getType().isVoidType() || !TransactionScopes.isTransactional(method)) {
                continue;
            }
            if (op.manager().deferred() && !op.customResolver()) {
                if (transactional == null) {
                    transactional = transactionSurroundsCache.getAsBoolean();
                }
                if (transactional) {
                    continue;
                }
            }
            inspect(scan, op);
        }
    }

    private static void inspect(Review scan, CacheOperations.Operation op) {
        MethodDeclaration method = op.method();
        for (MethodCallExpr call : Evidence.inside(method).filter(c -> Evidence.named(c, "setRollbackOnly")
                && !CodeContexts.isDeferred(c) && !ConstantValues.isUnreachable(c, method)).toList()) {
            if (!(call.getScope().orElse(null) instanceof MethodCallExpr scope)
                    || !Evidence.named(scope, "currentTransactionStatus")
                    || !Evidence.receiver(scope).endsWith("TransactionAspectSupport")) {
                continue;
            }
            BlockStmt block = call.findAncestor(BlockStmt.class).orElse(null);
            if (block != null && block.getStatements().stream().anyMatch(statement ->
                    statement instanceof ReturnStmt result && Evidence.before(call, result)
                            && cacheableResult(result, op.unless()))) {
                List<Violation.Step> path = scan.explainPaths() ? List.of(
                        scan.step(call, "Пометка транзакции для отката", 0),
                        scan.step(op.annotation(), "Запись результата в кеш", 0)) : List.of();
                scan.report(call, "Нормальный возврат из @CachePut после setRollbackOnly."
                        + " Проверьте синхронизацию кеша с коммитом и порядок аспектов", path);
            }
        }
    }

    private static boolean cacheableResult(ReturnStmt result, String unless) {
        String test = unless.replaceAll("\\s+", "");
        if (test.isEmpty() || test.equalsIgnoreCase("false")) {
            return true;
        }
        Expression value = result.getExpression().map(Nodes::unwrap).orElse(null);
        if (value == null) {
            return false;
        }
        if (test.equals("#result!=null") || test.equals("null!=#result")) {
            return value.isNullLiteralExpr();
        }
        if (test.equals("#result==null") || test.equals("null==#result")) {
            return value.isObjectCreationExpr() || value.isLiteralExpr() && !value.isNullLiteralExpr();
        }
        return false;
    }
}
