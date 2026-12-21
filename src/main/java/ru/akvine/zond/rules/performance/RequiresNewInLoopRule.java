package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.IterationTargets;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

@Component
public class RequiresNewInLoopRule extends AbstractRule implements ProjectRule {
    private static final String REQUIRES_NEW = "REQUIRES_NEW";

    @Override
    public String code() {
        return RuleCodes.REQUIRES_NEW_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет вызовы методов с Propagation.REQUIRES_NEW в цикле";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        CallGraph graph = CallGraph.of(sourceFiles);
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
                if (!Loops.isRepeated(call)) {
                    continue;
                }
                List<MethodDeclaration> targets = graph.targetsOf(call);
                if (targets.stream().noneMatch(this::opensNewTransaction)) {
                    continue;
                }
                List<MethodDeclaration> actual = IterationTargets.select(call, targets, classes);
                if (actual != targets && actual.stream().noneMatch(this::opensNewTransaction)) {
                    continue;
                }
                OptionalLong limit = IterationBounds.repetitionBound(call);
                boolean mixed = actual.stream().anyMatch(method -> !opensNewTransaction(method));
                String count = limit.isPresent() ? " (до " + limit.getAsLong() + " итераций)" : "";
                String detail = mixed ? "У одной из возможных реализаций указан" : "У целевого метода указан";
                Violation finding = violation(sourceFile, call,
                        "Вызов '" + call.getNameAsString() + "(...)' повторяется в цикле" + count + ". "
                                + detail + " REQUIRES_NEW. При вызове через прокси каждая итерация может открыть"
                                + " новую транзакцию. Проверьте стоимость и необходимость независимой фиксации.");
                boolean small = limit.isPresent() && IterationBounds.isSmallBound(limit.getAsLong());
                violations.add(small || mixed || call.getScope().isEmpty()
                        ? finding.withConfidence(Confidence.SUSPICION) : finding);
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    private boolean opensNewTransaction(MethodDeclaration method) {
        return TransactionalAnnotations.findEffective(method)
                .flatMap(TransactionalAnnotations::findOwnBehaviorPropagation)
                .filter(REQUIRES_NEW::equals)
                .isPresent();
    }
}
