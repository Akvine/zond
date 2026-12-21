package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Loggers;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class LoggingInLoopRule extends AbstractRule {
    private static final Set<String> PROBLEM_LEVELS = Set.of("warn", "error");

    @Override
    public String code() {
        return RuleCodes.LOGGING_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет логирование уровня info и выше внутри циклов";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        // debug и trace не трогаем: в рабочей среде они обычно выключены
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(Loggers::isLogCall)
                .filter(Loggers::isEnabledLevel)
                // Итерации цикла повторных попыток - это попытки, а не элементы данных: их считаные единицы
                .filter(CodeContexts::isRepeatedOverData)
                .filter(call -> !isErrorReport(call) && !isPrintedOnce(call) && !leavesLoopAfter(call))
                .map(call -> violation(sourceFile, call,
                        "Логирование " + call.getScope().orElseThrow() + "." + call.getNameAsString() + "(...) в цикле."
                                + " При большом числе итераций проверьте объём лога и возможность"
                                + " объединить однотипные сообщения."))
                .toList();
    }

    // log.info("Нужен пароль: {}", path); throw new PasswordRequiredException(path); - после записи цикл
    // заканчивается, вторая такая запись не появится
    private boolean leavesLoopAfter(MethodCallExpr call) {
        Optional<BlockStmt> block = call.findAncestor(BlockStmt.class);
        // return в теле лямбды заканчивает один ее вызов, а не весь перебор
        boolean isLambdaBody = block.flatMap(Node::getParentNode).filter(LambdaExpr.class::isInstance).isPresent();
        return block.flatMap(statements -> statements.getStatements().getLast())
                .filter(last -> last.isThrowStmt() || !isLambdaBody && (last.isReturnStmt() || last.isBreakStmt()))
                .isPresent();
    }

    // if (!headerPrinted) { log.info("Cleaning started"); headerPrinted = true; }: запись одна на весь обход
    private boolean isPrintedOnce(MethodCallExpr call) {
        Optional<IfStmt> branch = call.findAncestor(IfStmt.class)
                .filter(statement -> Nodes.isInside(call, statement.getThenStmt()));
        if (branch.isEmpty()) {
            return false;
        }
        Set<String> flags = branch.get().getCondition().findAll(NameExpr.class).stream()
                .map(NameExpr::getNameAsString)
                .collect(Collectors.toSet());
        return branch.get().getThenStmt().findAll(AssignExpr.class).stream()
                .filter(assignment -> assignment.getValue().isBooleanLiteralExpr())
                .flatMap(assignment -> assignment.getTarget().findAll(NameExpr.class).stream())
                .anyMatch(name -> flags.contains(name.getNameAsString()));
    }

    // Сообщение об ошибке, а не о ходе работы: запись в catch либо warn / error под условием. Она появляется
    // не на каждом элементе, а когда с элементом что-то не так, и убирать ее из цикла нельзя
    private boolean isErrorReport(MethodCallExpr call) {
        boolean problemLevel = PROBLEM_LEVELS.contains(call.getNameAsString());
        return CodeContexts.isInCatch(call) || problemLevel && (CodeContexts.isConditionalInIteration(call)
                || inFailureCallback(call) || retryingOffer(call));
    }

    private boolean inFailureCallback(MethodCallExpr call) {
        return call.findAncestor(LambdaExpr.class)
                .filter(lambda -> lambda.getParentNode().orElse(null) instanceof MethodCallExpr operation
                        && Set.of("exceptionally", "exceptionallyAsync", "exceptionallyCompose", "exceptionallyComposeAsync",
                        "onErrorResume", "doOnError", "onErrorContinue").contains(operation.getNameAsString()))
                .isPresent();
    }

    private boolean retryingOffer(MethodCallExpr call) {
        if (!(Loops.enclosingIteration(call).orElse(null) instanceof WhileStmt loop)
                || !(Nodes.unwrap(loop.getCondition()) instanceof UnaryExpr test)
                || test.getOperator() != UnaryExpr.Operator.LOGICAL_COMPLEMENT
                || !(Nodes.unwrap(test.getExpression()) instanceof MethodCallExpr offer)
                || !offer.getNameAsString().equals("offer") || offer.getScope().isEmpty()
                || offer.getArguments().isEmpty() || !offer.getArgument(0).isNameExpr()) {
            return false;
        }
        return loop.getBody().findFirst(MethodCallExpr.class, attempt -> attempt.getNameAsString().equals("poll")
                && attempt.getScope().equals(offer.getScope())).isPresent();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
