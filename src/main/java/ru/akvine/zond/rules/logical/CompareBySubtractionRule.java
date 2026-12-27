package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.algorithms.ComparatorArithmetic;
import ru.akvine.zond.rules.support.algorithms.ComparatorSites;

import java.util.ArrayList;
import java.util.List;

@Component
public class CompareBySubtractionRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.COMPARE_BY_SUBTRACTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Вычитание в компараторе может изменить знак разности";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            if (ComparatorSites.method(method) && method.getBody().isPresent()) {
                report(sourceFile, ComparatorSites.results(method), violations);
            }
        }
        for (LambdaExpr lambda : sourceFile.nodesOf(LambdaExpr.class)) {
            if (ComparatorSites.lambda(lambda)) {
                report(sourceFile, ComparatorSites.results(lambda), violations);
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

    private void report(SourceFile file, List<Expression> results, List<Violation> violations) {
        for (Expression result : results) {
            BinaryExpr difference = ComparatorArithmetic.riskyDifference(result);
            if (difference != null) {
                violations.add(violation(file, difference, "Разность '" + difference
                        + "' может выйти за диапазон результата. Сравните операнды через "
                        + "Integer.compare, Long.compare или Comparator.comparing"));
            }
        }
    }
}
