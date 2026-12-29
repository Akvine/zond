package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.GuardedMapAction;
import ru.akvine.zond.rules.support.MapWriters;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Component
public class CheckThenActRule extends AbstractRule {
    private static final String CONTAINS_KEY = "containsKey";

    @Override
    public String code() {
        return RuleCodes.CHECK_THEN_ACT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет на конкурентной карте проверку и действие отдельными вызовами";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        MapWriters writers = new MapWriters(sourceFile);
        for (IfStmt ifStmt : sourceFile.nodesOf(IfStmt.class)) {
            for (MethodCallExpr check : ifStmt.getCondition().findAll(MethodCallExpr.class)) {
                if (!GuardedMapAction.concurrentRead(check)) {
                    continue;
                }
                MapWriters.Conflict risk = new GuardedMapAction(check, writers).find(ifStmt).orElse(null);
                if (risk == null) {
                    continue;
                }
                Expression map = check.getScope().orElseThrow();
                String name = Nodes.text(map);
                Violation finding;
                if (risk.competing() != null) {
                    finding = violation(sourceFile, ifStmt, "Карта '" + name + "' может измениться между проверкой и действием."
                            + risk.detail()).withConfidence(Confidence.SUSPICION);
                } else if (writesSameValue(ifStmt, check)) {
                    finding = violation(sourceFile, ifStmt, "Обе ветки записывают одно значение в '" + name
                            + "'. Если нужна безусловная запись, одного put(key, value) достаточно."
                            + " При конкурентном удалении replace может ничего не записать.")
                            .withConfidence(Confidence.SUSPICION);
                } else {
                    finding = violation(sourceFile, ifStmt, "Проверка и действие на '" + name
                            + "' выполняются отдельными вызовами. При конкуренции состояние может измениться между ними."
                            + " Проверьте, подходит ли одна атомарная операция putIfAbsent, compute или remove.");
                }
                violations.add(explainPaths() ? finding.withSteps(risk.steps(sourceFile.path())) : finding);
                break;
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
        return ErrorType.CONCURRENCY;
    }

    public boolean writesSameValue(IfStmt branch, MethodCallExpr check) {
        if (branch.getCondition() != check || !CONTAINS_KEY.equals(check.getNameAsString())) {
            return false;
        }
        MethodCallExpr replace = singleAction(branch.getThenStmt()).orElse(null);
        MethodCallExpr put = branch.getElseStmt().flatMap(this::singleAction).orElse(null);
        return replace != null && put != null && replace.getNameAsString().equals("replace")
                && put.getNameAsString().equals("put") && replace.getArguments().size() == 2
                && check.getArgument(0).equals(replace.getArgument(0))
                && replace.getArguments().equals(put.getArguments()) && replace.getScope().equals(check.getScope())
                && put.getScope().equals(check.getScope()) && put.getArguments().stream()
                .allMatch(value -> value.isLiteralExpr() || value.isNameExpr());
    }

    public Optional<MethodCallExpr> singleAction(Statement statement) {
        Statement body = statement;
        if (statement.isBlockStmt() && statement.asBlockStmt().getStatements().size() == 1) {
            body = statement.asBlockStmt().getStatement(0);
        }
        return body.isExpressionStmt() && body.asExpressionStmt().getExpression() instanceof MethodCallExpr call
                ? Optional.of(call) : Optional.empty();
    }
}
