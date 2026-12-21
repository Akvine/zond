package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LambdaArguments;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.TestClasses;

@Component
public class FutureWithoutErrorHandlingRule extends AbstractRule {
    private static final Set<String> START_METHODS = Set.of("supplyAsync", "runAsync");

    // Операции, после которых ошибка не потеряется: ее обработают либо получат вместе с результатом
    private static final Set<String> HANDLING_METHODS = Set.of(
            "exceptionally", "exceptionallyAsync", "exceptionallyCompose", "exceptionallyComposeAsync",
            "handle", "handleAsync", "whenComplete", "whenCompleteAsync", "join", "get");
    private static final Set<String> MAPPERS = Set.of(
            "map", "flatMap", "thenApply", "thenApplyAsync", "thenCompose", "thenComposeAsync",
            "supplyAsync", "computeIfAbsent", "computeIfPresent", "compute", "orElseGet", "generate");

    @Override
    public String code() {
        return RuleCodes.FUTURE_WITHOUT_ERROR_HANDLING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет CompletableFuture, запущенный без обработки ошибки и без ожидания результата";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> START_METHODS.contains(call.getNameAsString()))
                .filter(call -> MethodCalls.isStaticCallOn(call, "java.util.concurrent.CompletableFuture")
                        || call.getScope().isEmpty() && isImported(call))
                .filter(call -> isDiscardedWithoutHandling(call) && !TestClasses.isInside(call))
                .map(call -> violation(
                        sourceFile,
                        call,
                        "CompletableFuture." + call.getNameAsString() + "(...) запускает задачу."
                                + " Код не наблюдает завершение цепочки. Исключения, вышедшие за пределы задачи,"
                                + " могут остаться без обработки. Проверьте whenComplete(...) или exceptionally(...)."))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.EXCEPTION;
    }

    private boolean isImported(MethodCallExpr call) {
        String owner = "java.util.concurrent.CompletableFuture";
        return call.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> item.isStatic() && (item.isAsterisk()
                        ? item.getNameAsString().equals(owner)
                        : item.getNameAsString().equals(owner + "." + call.getNameAsString())));
    }

    private boolean isDiscardedWithoutHandling(MethodCallExpr start) {
        Node current = start;
        Node parent = current.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr
                || parent instanceof MethodCallExpr call && call.getScope().orElse(null) == current) {
            if (parent instanceof MethodCallExpr stage && HANDLING_METHODS.contains(stage.getNameAsString())) {
                return false;
            }
            current = parent;
            parent = current.getParentNode().orElse(null);
        }
        if (!(parent instanceof ExpressionStmt statement)) {
            return false;
        }
        // JavaParser также представляет x -> future(x) как ExpressionStmt.
        // В map результат передаётся дальше, в forEach он действительно теряется.
        return !(statement.getParentNode().orElse(null) instanceof LambdaExpr lambda && returnsFuture(lambda));
    }

    private boolean returnsFuture(LambdaExpr lambda) {
        Node parent = lambda.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr) {
            parent = parent.getParentNode().orElse(null);
        }
        if (parent instanceof VariableDeclarator variable) {
            return LambdaArguments.returnsValue(variable.getType());
        }
        if (parent instanceof CastExpr cast) {
            return LambdaArguments.returnsValue(cast.getType());
        }
        return parent instanceof MethodCallExpr call && MAPPERS.contains(call.getNameAsString());
    }
}
