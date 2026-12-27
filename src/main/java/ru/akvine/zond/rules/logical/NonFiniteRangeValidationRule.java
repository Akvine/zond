package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.exceptions.FloatingInput;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.NaNValidationPath;
import ru.akvine.zond.rules.support.Nodes;

@Component
public class NonFiniteRangeValidationRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.NON_FINITE_RANGE_VALIDATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет проверки диапазона после разбора float или double, пропускающие значение NaN";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public List<Violation> check(SourceFile file) {
        Set<Node> readers = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
            if (FloatingInput.candidate(call)) {
                Nodes.enclosingCallable(call).ifPresent(readers::add);
            }
        }
        if (readers.isEmpty()) {
            return List.of();
        }
        List<Violation> findings = new ArrayList<>();
        Set<MethodCallExpr> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        for (IfStmt check : file.nodesOf(IfStmt.class)) {
            if (!readers.contains(Nodes.enclosingCallable(check).orElse(null))
                    || !NaNValidationPath.rejects(check.getThenStmt())
                    || ConstantValues.isUnreachable(check, Nodes.enclosingCallable(check).orElse(null))) {
                continue;
            }
            inspect(file, check, reported, findings);
        }
        return findings;
    }

    private void inspect(SourceFile file, IfStmt check, Set<MethodCallExpr> reported, List<Violation> findings) {
        FloatingInput example = null;
        for (BinaryExpr comparison : check.getCondition().findAll(BinaryExpr.class, NaNValidationPath::ordered)) {
            for (Expression operand : List.of(comparison.getLeft(), comparison.getRight())) {
                FloatingInput input = FloatingInput.from(operand).orElse(null);
                if (input == null || reported.contains(input.parse()) || !new NaNValidationPath(input).bypasses(check)) {
                    continue;
                }
                // Обе границы могут быть разобраны из строк. Для одного условия достаточно одного сообщения.
                reported.add(input.parse());
                if (example == null || input.constantNaN()) {
                    example = input;
                }
            }
        }
        if (example != null) {
            findings.add(finding(file, check, example));
        }
    }

    private Violation finding(SourceFile file, IfStmt check, FloatingInput input) {
        String parse = input.type() + "." + input.parse().getNameAsString();
        String message = parse + " принимает строку NaN без исключения. Для NaN сравнения <, <=, > и >= "
                + "дают false, поэтому проверка диапазона его пропускает. Если требуется конечное число, "
                + "проверьте " + input.type() + ".isFinite до сравнения.";
        Violation issue = violation(file, check, message).withConfidence(Confidence.PROBABLE);
        if (input.constantNaN()) {
            issue = issue.confirmedBySyntax("В коде передана константа NaN.");
        }
        if (!explainPaths()) {
            return issue;
        }
        int line = input.parse().getBegin().map(position -> position.line).orElse(issue.line());
        return issue.withSteps(List.of(
                new Violation.Step(file.path(), line, "Разбор числа через " + parse, 0),
                new Violation.Step(file.path(), issue.line(), "При NaN условие отклонения ложно", 0)));
    }
}
