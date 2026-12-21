package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.expr.BinaryExpr;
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
import ru.akvine.zond.rules.support.CollectionKinds;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class CheckThenActRule extends AbstractRule {
    private static final String CONTAINS_KEY = "containsKey";
    private static final String GET = "get";
    private static final Set<String> ACTIONS = Set.of("put", "remove", "replace");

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
        for (IfStmt ifStmt : sourceFile.nodesOf(IfStmt.class)) {
            for (MethodCallExpr check : ifStmt.getCondition().findAll(MethodCallExpr.class)) {
                if (check.getArguments().size() != 1 || check.getScope().isEmpty()
                        || !CONTAINS_KEY.equals(check.getNameAsString()) && !isNullComparedGet(check)) {
                    continue;
                }
                Expression map = check.getScope().get();
                if (!CollectionKinds.isConcurrentMap(map) || !actsOn(ifStmt, map, check.getArgument(0))) {
                    continue;
                }
                String name = Nodes.text(map);
                if (writesSameValue(ifStmt, check)) {
                    violations.add(violation(sourceFile, ifStmt, "Обе ветки записывают одно значение в '" + name
                            + "'. Если нужна безусловная запись, одного put(key, value) достаточно."
                            + " При конкурентном удалении replace может ничего не записать.")
                            .withConfidence(Confidence.SUSPICION));
                } else {
                    violations.add(violation(sourceFile, ifStmt, "Проверка и действие на '" + name
                            + "' выполняются отдельными вызовами. При конкуренции состояние может измениться между ними."
                            + " Проверьте, подходит ли одна атомарная операция putIfAbsent, compute или remove."));
                }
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

    private boolean actsOn(IfStmt branch, Expression map, Expression key) {
        return branch.findAll(MethodCallExpr.class).stream()
                .filter(call -> !Nodes.isInside(call, branch.getCondition()) && !Nodes.isInNestedScope(call, branch))
                .filter(call -> ACTIONS.contains(call.getNameAsString()) && !call.getArguments().isEmpty())
                .filter(call -> call.getScope().filter(scope -> sameMap(scope, map)).isPresent())
                .map(call -> Nodes.unwrap(call.getArgument(0)))
                .anyMatch(other -> !key.isStringLiteralExpr() || !other.isStringLiteralExpr() || key.equals(other));
    }

    private boolean sameMap(Expression left, Expression right) {
        if (left.equals(right)) {
            return true;
        }
        return LocalTypes.findDeclaration(left)
                .filter(declaration -> LocalTypes.findDeclaration(right).orElse(null) == declaration).isPresent();
    }

    private boolean writesSameValue(IfStmt branch, MethodCallExpr check) {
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

    private Optional<MethodCallExpr> singleAction(Statement statement) {
        Statement body = statement;
        if (statement.isBlockStmt() && statement.asBlockStmt().getStatements().size() == 1) {
            body = statement.asBlockStmt().getStatement(0);
        }
        return body.isExpressionStmt() && body.asExpressionStmt().getExpression() instanceof MethodCallExpr call
                ? Optional.of(call) : Optional.empty();
    }

    private boolean isNullComparedGet(MethodCallExpr call) {
        return GET.equals(call.getNameAsString())
                && call.getParentNode()
                .filter(parent -> parent instanceof BinaryExpr binary
                        && (binary.getLeft().isNullLiteralExpr() || binary.getRight().isNullLiteralExpr()))
                .isPresent();
    }
}
