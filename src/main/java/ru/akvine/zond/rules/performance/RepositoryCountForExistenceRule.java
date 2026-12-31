package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.QueryRead;
import ru.akvine.zond.rules.support.QueryTargets;
import ru.akvine.zond.rules.support.SharedState;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.StreamDemand;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * orderRepository.countByClientId(id) > 0: чтобы ответить "есть ли хоть одна", база пересчитывает все подходящие
 * строки. existsByClientId(id) останавливается на первой.
 */
@Component
public class RepositoryCountForExistenceRule extends AbstractRule {
    private static final Pattern COUNT = Pattern.compile("count([A-Z].*)?");
    // count > 0, count != 0, count == 0, count <= 0
    private static final Set<BinaryExpr.Operator> ZERO_CHECKS = Set.of(
            BinaryExpr.Operator.GREATER, BinaryExpr.Operator.NOT_EQUALS, BinaryExpr.Operator.EQUALS,
            BinaryExpr.Operator.LESS_EQUALS);
    // count >= 1, count < 1. Сравнения "ровно один" и "больше одного" первой строкой не проверить
    private static final Set<BinaryExpr.Operator> ONE_CHECKS = Set.of(
            BinaryExpr.Operator.GREATER_EQUALS, BinaryExpr.Operator.LESS);
    private static final Map<BinaryExpr.Operator, BinaryExpr.Operator> MIRRORED = Map.of(
            BinaryExpr.Operator.GREATER, BinaryExpr.Operator.LESS,
            BinaryExpr.Operator.LESS, BinaryExpr.Operator.GREATER,
            BinaryExpr.Operator.GREATER_EQUALS, BinaryExpr.Operator.LESS_EQUALS,
            BinaryExpr.Operator.LESS_EQUALS, BinaryExpr.Operator.GREATER_EQUALS);

    @Override
    public String code() {
        return RuleCodes.REPOSITORY_COUNT_FOR_EXISTENCE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет проверку существования записи через count-запрос репозитория вместо existsBy";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (BinaryExpr comparison : sourceFile.nodesOf(BinaryExpr.class)) {
            BinaryExpr.Operator operator = comparison.getOperator();
            if (!ZERO_CHECKS.contains(operator) && !ONE_CHECKS.contains(operator)) {
                continue;
            }
            MethodCallExpr call = countQuery(comparison.getLeft());
            if (call == null) {
                call = countQuery(comparison.getRight());
                if (call == null || !isExistenceBound(MIRRORED.getOrDefault(operator, operator), comparison.getLeft())) {
                    continue;
                }
            } else if (!isExistenceBound(operator, comparison.getRight())) {
                continue;
            }
            if (!TestClasses.isFixture(sourceFile, comparison) && !ConstantValues.isUnreachable(comparison, null)
                    && !LazyPipeline.insideDormantCallback(comparison)) {
                Violation finding = violation(sourceFile, comparison,
                        "Результат " + call.getNameAsString() + " используется только для проверки наличия записей."
                                + " Для больших выборок рассмотрите existsBy или EXISTS."
                                + " Хранилище сможет остановить поиск на первом совпадении.");
                if (explainPaths()) {
                    int line = call.getName().getBegin().map(position -> position.line).orElse(finding.line());
                    finding = finding.withSteps(List.of(
                            new Violation.Step(finding.file(), line, "подсчёт записей", 0),
                            new Violation.Step(finding.file(), finding.line(), "проверка наличия", 0)));
                }
                violations.add(finding);
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    // repository.count(), repository.countByStatus(status), repository.countAllByOwner(owner)
    public MethodCallExpr countQuery(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isNameExpr() && (!(LocalTypes.initialExpression(value) instanceof MethodCallExpr initial)
                || !COUNT.matcher(initial.getNameAsString()).matches())) {
            return null;
        }
        for (int step = 0; step < 8 && value.isNameExpr(); step++) {
            VariableDeclarator local = LocalTypes.stableLocal(value).orElse(null);
            if (local == null || local.getInitializer().isEmpty() || StreamDemand.singleRead(local) != value
                    || SharedState.execution(local) != SharedState.execution(expression)) {
                return null;
            }
            value = Nodes.unwrap(local.getInitializer().orElseThrow());
        }
        if (!(value instanceof MethodCallExpr call) || !COUNT.matcher(call.getNameAsString()).matches()
                || !QueryRead.repository(call)) {
            return null;
        }
        TypeDeclaration<?> owner = QueryRead.owner(call.getScope().orElseThrow());
        MethodDeclaration method = QueryTargets.method(call, owner);
        if (owner != null && !QueryRead.storage(owner, method)) {
            return null;
        }
        if (method != null && Queries.find(method).isPresent()) {
            SqlTokens sql = Queries.find(method).flatMap(Queries::text).map(SqlTokens::parse).orElse(SqlTokens.EMPTY);
            int start = sql.command();
            if (!sql.is(start, "select") || !sql.is(start + 1, "count") || !sql.is(start + 2, "(")
                    || sql.find(start + 3, 0, "group") >= 0) {
                return null;
            }
        }
        return call;
    }

    public boolean isExistenceBound(BinaryExpr.Operator operator, Expression expression) {
        Object bound = ConstantValues.evaluate(expression).orElse(null);
        return Long.valueOf(0).equals(bound) && ZERO_CHECKS.contains(operator)
                || Long.valueOf(1).equals(bound) && ONE_CHECKS.contains(operator);
    }
}
