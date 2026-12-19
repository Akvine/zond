package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.body.TypeDeclaration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

@Component
public class FrequencyInLoopRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.FREQUENCY_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторный подсчёт частот через Collections.frequency в цикле";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("frequency") || call.getArguments().size() != 2
                    || !jdkFrequency(call) || TestClasses.isInside(call)) {
                continue;
            }
            Expression items = Nodes.unwrap(call.getArgument(0));
            if (LinearSources.repeatedSource(call, items).isPresent() && LinearSources.isCollection(items)) {
                violations.add(violation(sourceFile, call.getName(),
                        "'" + Nodes.text(call) + "' каждый раз просматривает всю коллекцию. Для N запросов по M"
                                + " элементам это O(N×M). " + advice(call)));
            }
        }
        return violations;
    }

    private String advice(MethodCallExpr call) {
        if (call.getParentNode().orElse(null) instanceof BinaryExpr test && test.getLeft() == call) {
            long threshold = IterationBounds.nonNegative(test.getRight());
            if (test.getOperator() == BinaryExpr.Operator.GREATER && threshold == 1
                    || test.getOperator() == BinaryExpr.Operator.GREATER_EQUALS && threshold == 2) {
                return "Если достаточно обнаружить любой дубликат, пройдите набор один раз и проверяйте результат"
                        + " HashSet.add. Если важен первый элемент с повтором в исходном порядке, заранее соберите"
                        + " частоты через Map.merge";
            }
        }
        return "Для неизменных данных подсчитайте частоты за один проход через Map.merge и читайте их через"
                + " getOrDefault. При изменениях обновляйте счётчики";
    }

    private boolean jdkFrequency(MethodCallExpr call) {
        if (call.getScope().isPresent()) {
            return MethodCalls.isStaticCallOn(call, "java.util.Collections");
        }
        return call.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> item.isStatic() && (item.getNameAsString().equals("java.util.Collections.frequency")
                        || item.isAsterisk() && item.getNameAsString().equals("java.util.Collections")))
                && call.findAncestor(TypeDeclaration.class)
                        .map(type -> DeclaredMembers.of(type).methods("frequency").isEmpty()).orElse(false);
    }
}
