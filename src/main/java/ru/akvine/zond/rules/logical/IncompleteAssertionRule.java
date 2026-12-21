package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.TestAssertions;

import java.util.List;
import java.util.Set;

@Component
public class IncompleteAssertionRule extends AbstractRule {
    // AssertJ и Truth: сам вызов ничего не проверяет, проверка - в методе, который идет следом
    private static final Set<String> ASSERTION_STARTS = Set.of("assertThat", "assertThatCode");
    private static final Set<String> DESCRIPTIONS = Set.of(
            "as", "describedAs", "withFailMessage", "overridingErrorMessage");

    @Override
    public String code() {
        return RuleCodes.INCOMPLETE_ASSERTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет assertThat(...) без вызова проверки";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        // Оператор целиком - это assertThat(value); за ним нет isEqualTo, isTrue и т.п.
        return sourceFile.nodesOf(ExpressionStmt.class).stream()
                .filter(statement -> statement.getExpression().isMethodCallExpr())
                .map(statement -> statement.getExpression().asMethodCallExpr())
                .filter(call -> !isExpressionLambda(call))
                .filter(this::unfinished)
                .map(call -> violation(sourceFile, call, "'" + call + "' не содержит завершающей проверки."
                        + " Добавьте проверку ожидаемого результата, например isTrue(), isEqualTo() или doesNotThrowAnyException()."))
                .toList();
    }

    private boolean isExpressionLambda(MethodCallExpr call) {
        if (!(call.getParentNode().flatMap(statement -> statement.getParentNode()).orElse(null) instanceof LambdaExpr lambda)) {
            return false;
        }
        return !(lambda.getParentNode().orElse(null) instanceof MethodCallExpr invocation)
                || !Set.of("forEach", "forEachOrdered", "ifPresent", "ifPresentOrElse", "thenAccept", "accept", "run")
                .contains(invocation.getNameAsString());
    }

    private boolean unfinished(MethodCallExpr last) {
        MethodCallExpr call = last;
        while (DESCRIPTIONS.contains(call.getNameAsString())
                && call.getScope().orElse(null) instanceof MethodCallExpr previous) {
            call = previous;
        }
        // assertThatThrownBy уже проверяет факт исключения. У Hamcrest второй аргумент содержит Matcher.
        return ASSERTION_STARTS.contains(call.getNameAsString())
                && call.getArguments().size() == 1 && TestAssertions.libraryCall(call);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // Правило проверяет сами тесты
    @Override
    public boolean appliesToTests() {
        return true;
    }
}
