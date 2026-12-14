package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AsyncFacts;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class AsyncMutableArgumentRule extends EnterpriseRule {
    private static final Pattern SHARED_TYPE = Pattern.compile("Concurrent.*|CopyOnWrite.*|EntityManager");

    public AsyncMutableArgumentRule() {
        super(RuleCodes.ASYNC_MUTABLE_ARGUMENT_RULE_CODE,
                "Объект изменяется после передачи в фоновую задачу без ожидания",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("submit", "execute", "supplyAsync", "runAsync").filter(Evidence::asyncCall)
                .forEach(task -> check(scan, task));
        scan.methods().filter(TransactionScopes::isAsync).forEach(m ->
                scan.graph().callsTo(m).stream().filter(c ->
                        TransactionScopes.throughProxy(c.site(), m))
                        .forEach(c -> check(scan, c.site())));
    }

    private void check(Review scan, MethodCallExpr task) {
        method(task).stream()
                .flatMap(Evidence::inside)
                .filter(AsyncFacts::mutation)
                .filter(
                        c ->
                                before(task, c)
                                        && !CodeContexts.isDeferred(c)
                                        && c.getScope().isPresent())
                .filter(c -> !waited(task, c))
                .forEach(
                        change -> {
                            Expression value = change.getScope().orElseThrow();
                            if (!value.isNameExpr() && !value.isFieldAccessExpr()) {
                                return;
                            }
                            boolean captured =
                                    task.getArguments().stream()
                                            .anyMatch(
                                                    a ->
                                                            same(a, value)
                                                                    || a.isLambdaExpr()
                                                                            && a.findFirst(
                                                                                            NameExpr
                                                                                                    .class,
                                                                                            n ->
                                                                                                    same(
                                                                                                            n,
                                                                                                            value))
                                                                                    .isPresent());
                            if (!captured
                                    || SHARED_TYPE
                                            .matcher(LocalTypes.typeOf(value).orElse(""))
                                            .matches()
                                    || LocalTypes.findInitializer(value)
                                            .filter(
                                                    init ->
                                                            init instanceof MethodCallExpr call
                                                                    && named(
                                                                            call,
                                                                            "createEntityManager"))
                                            .isPresent()) {
                                return;
                            }
                            scan.report(
                                    change,
                                    "Передайте снимок " + value + " в " + task.getNameAsString());
                        });
    }
}
