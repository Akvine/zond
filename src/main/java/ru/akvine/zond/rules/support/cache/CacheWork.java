package ru.akvine.zond.rules.support.cache;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Прямые действия метода и его локальных помощников. Отложенные лямбды не выполняются при каждом вызове. */
public final class CacheWork {
    private static final int MAX_METHODS = 12;
    private static final int MAX_DEPTH = 4;
    private static final int MAX_CALLS = 256;
    private final Set<MethodDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<MethodCallExpr> calls = new ArrayList<>();

    private CacheWork() {
    }

    public static List<MethodCallExpr> calls(Review scan, MethodDeclaration method) {
        CacheWork path = new CacheWork();
        path.add(scan, method, 0);
        return List.copyOf(path.calls);
    }

    private void add(Review scan, MethodDeclaration method, int depth) {
        if (depth >= MAX_DEPTH || seen.size() >= MAX_METHODS || !seen.add(method)) {
            return;
        }
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (calls.size() >= MAX_CALLS) {
                return;
            }
            if (Nodes.isInNestedScope(call, method) || ConstantValues.isUnreachable(call, method)) {
                continue;
            }
            calls.add(call);
            if (call.getScope().map(Expression::isThisExpr).orElse(true)) {
                Evidence.target(scan, call).filter(target -> target.getParentNode().orElse(null)
                                == method.getParentNode().orElse(null))
                        .ifPresent(target -> add(scan, target, depth + 1));
            }
        }
    }
}
