package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.algorithms.ComparatorSites;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * (a, b) -> a.getPrice() > b.getPrice() ? 1 : -1: такой компаратор никогда не возвращает 0, и равные элементы
 * сравниваются "больше" в обе стороны. Сортировка большого списка падает с "Comparison method violates its
 * general contract!", TreeSet и TreeMap перестают находить уже лежащие в них элементы
 */
@Component
public class ComparatorContractRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.COMPARATOR_CONTRACT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Компаратор не возвращает ноль для равных элементов";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            if (ComparatorSites.method(method) && method.getBody().isPresent()) {
                report(sourceFile, method, ComparatorSites.results(method), violations);
            }
        }
        for (LambdaExpr lambda : sourceFile.nodesOf(LambdaExpr.class)) {
            if (ComparatorSites.lambda(lambda)) {
                report(sourceFile, lambda, ComparatorSites.results(lambda), violations);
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
        return ErrorType.LOGICAL;
    }

    private void report(SourceFile sourceFile, Node comparator, List<Expression> results, List<Violation> violations) {
        // Для обычного метода с именем compare оставляем требование явного ветвления.
        boolean ternary = results.stream().anyMatch(result -> Nodes.unwrap(result) instanceof ConditionalExpr);
        if (!results.isEmpty() && (ternary || comparator instanceof LambdaExpr
                || comparator instanceof MethodDeclaration method && ComparatorSites.implementsOrdering(method))
                && results.stream().allMatch(this::isNeverZero)) {
            violations.add(violation(sourceFile, comparator,
                    "Компаратор никогда не возвращает 0: равные элементы получаются \"больше\" друг друга в обе"
                            + " стороны, и сортировка может завершиться с \"Comparison method violates its general contract!\","
                            + " возможны ошибки в TreeSet и TreeMap; сравнивайте через Integer.compare(a, b)"
                            + " или Comparator.comparing(...)"));
        }
    }

    // 1, -1 и тернарный оператор, все ветки которого - такие же ненулевые числа
    private boolean isNeverZero(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof ConditionalExpr ternary) {
            return isNeverZero(ternary.getThenExpr()) && isNeverZero(ternary.getElseExpr());
        }
        if (value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.MINUS) {
            return isNeverZero(unary.getExpression());
        }
        return value.isIntegerLiteralExpr() && literal(value).filter(number -> number != 0).isPresent();
    }

    private Optional<Long> literal(Expression value) {
        try {
            return Optional.of(value.asIntegerLiteralExpr().asNumber().longValue());
        } catch (NumberFormatException exception) {
            return Optional.empty();
        }
    }

}
