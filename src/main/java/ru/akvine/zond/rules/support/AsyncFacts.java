package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import lombok.experimental.UtilityClass;

import java.util.*;

import static ru.akvine.zond.rules.support.Evidence.*;

@UtilityClass
public class AsyncFacts {
    // Только известное создание пула и ожидание без таймаута именно своей вложенной задачи.
    public void starvation(Review scan, boolean single) {
        scan.calls("submit", "execute", "supplyAsync", "runAsync").forEach(task -> {
            Optional<Expression> pool = executor(task);
            long count = pool.flatMap(LocalTypes::findInitializer)
                    .filter(Expression::isMethodCallExpr).map(Expression::asMethodCallExpr)
                    .map(AsyncFacts::size).orElse(-1L);
            if (count < 1 || single != (count == 1)) return;
            for (LambdaExpr lambda : task.getArguments().stream().filter(Expression::isLambdaExpr)
                    .map(Expression::asLambdaExpr).toList()) {
                inside(lambda).filter(wait -> named(wait, "get", "join") && wait.getArguments().isEmpty()
                        && wait.findAncestor(LambdaExpr.class).orElse(null) == lambda)
                        .forEach(wait -> wait.getScope().map(v -> LocalTypes.findInitializer(v).orElse(v))
                                .filter(Expression::isMethodCallExpr).map(Expression::asMethodCallExpr)
                                .filter(inner -> named(inner, "submit", "supplyAsync", "runAsync")
                                        && Nodes.isInside(inner, lambda))
                                .flatMap(AsyncFacts::executor).filter(p -> same(pool.orElseThrow(), p))
                                .ifPresent(p -> scan.report(wait, "Число потоков в пуле " + p + " — " + count
                                        + ". Вынесите ожидание за пределы задачи")));
            }
        });
    }

    private Optional<Expression> executor(MethodCallExpr c) {
        if (named(c, "submit", "execute")) return c.getScope();
        return c.getArguments().size() == 2 ? Optional.of(c.getArgument(1)) : Optional.empty();
    }

    private long size(MethodCallExpr c) {
        if (!receiver(c).equals("Executors")) return -1;
        if (named(c, "newSingleThreadExecutor", "newSingleThreadScheduledExecutor")) return 1;
        return named(c, "newFixedThreadPool", "newScheduledThreadPool") && !c.getArguments().isEmpty()
                ? positive(literal(c.getArgument(0))) : -1;
    }

    public boolean mutation(MethodCallExpr call) {
        return PersistenceFacts.setter(call) || named(call, "add", "addAll", "clear", "put", "remove", "append", "sort");
    }

    public boolean asynchronous(Review scan, MethodCallExpr call) {
        return asyncCall(call) || target(scan, call).filter(t -> TransactionScopes.throughProxy(call, t)
                && TransactionScopes.isAsync(t)).isPresent();
    }
}
