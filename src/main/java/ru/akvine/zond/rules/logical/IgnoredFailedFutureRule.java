package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

@Component
public class IgnoredFailedFutureRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.IGNORED_FAILED_FUTURE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет потерянные сигналы об ошибках в асинхронном и реактивном коде";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public static final Map<String, String> FACTORIES = Map.of(
            "CompletableFuture.failedFuture", "java.util.concurrent.CompletableFuture",
            "CompletableFuture.failedStage", "java.util.concurrent.CompletableFuture",
            "Futures.immediateFailedFuture", "com.google.common.util.concurrent.Futures",
            "Mono.error", "reactor.core.publisher.Mono",
            "Flux.error", "reactor.core.publisher.Flux");

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ExpressionStmt statement : sourceFile.nodesOf(ExpressionStmt.class)) {
            if (!(statement.getExpression() instanceof MethodCallExpr call)
                    || call.getArguments().size() != 1 || !isFailureFactory(call)
                    || isImplicitResult(statement)) {
                continue;
            }
            violations.add(violation(sourceFile, call, "Результат " + call.getNameAsString()
                    + " отброшен. Этот вызов создаёт объект, содержащий ошибку. "
                    + "Верните его или передайте в асинхронную цепочку, чтобы ошибка дошла до вызывающего кода"));
        }
        return violations;
    }

    // JavaParser представляет результат лямбды и ветки switch-выражения как ExpressionStmt.
    public boolean isImplicitResult(ExpressionStmt statement) {
        return statement.getParentNode().filter(parent -> parent instanceof LambdaExpr
                || parent instanceof SwitchEntry entry && entry.getType() == SwitchEntry.Type.EXPRESSION
                && entry.getParentNode().filter(SwitchExpr.class::isInstance).isPresent()).isPresent();
    }

    public boolean isFailureFactory(MethodCallExpr call) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null || !scope.isNameExpr() && !scope.isFieldAccessExpr()) {
            return false;
        }
        String name = scope.isNameExpr() ? scope.asNameExpr().getNameAsString()
                : scope.asFieldAccessExpr().getNameAsString();
        String owner = FACTORIES.get(name + "." + call.getNameAsString());
        if (owner == null) {
            return false;
        }
        return owner.equals(scope.toString()) || scope.isNameExpr() && LocalTypes.findDeclaration(scope).isEmpty()
                && LibraryTypes.imported(scope, owner, name);
    }
}
