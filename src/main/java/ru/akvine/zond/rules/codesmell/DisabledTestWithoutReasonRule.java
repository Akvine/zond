package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.expr.AnnotationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.JUnitDisabling;
import ru.akvine.zond.rules.support.QueryConstants;

import java.util.List;
import java.util.Set;

@Component
public class DisabledTestWithoutReasonRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.DISABLED_TEST_WITHOUT_REASON_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет отключенные тесты без указания причины";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(AnnotationExpr.class).stream()
                .filter(JUnitDisabling::applicable)
                .filter(annotation -> !hasReason(annotation))
                .map(annotation -> violation(sourceFile, annotation, message(annotation)))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    private String message(AnnotationExpr annotation) {
        String name = annotation.getName().getIdentifier();
        if (JUnitDisabling.differentEngine(annotation)) {
            return "@" + name + " без причины применяется к тесту другой версии JUnit."
                    + " Проверьте поддержку миграции и используйте аннотацию тестового движка с причиной отключения.";
        }
        if (JUnitDisabling.missingTest(annotation)) {
            return "@" + name + " без причины на методе без аннотации теста."
                    + " Проверьте, будет ли тест обнаружен после снятия ограничения.";
        }
        return "@" + name + " без причины. Укажите условие возврата теста или номер задачи.";
    }

    private boolean hasReason(AnnotationExpr annotation) {
        return AnnotationValues.expressions(annotation, Set.of("value")).stream()
                .flatMap(value -> new QueryConstants().resolve(value).stream())
                .anyMatch(reason -> !reason.isBlank());
    }

    // Правило проверяет сами тесты
    @Override
    public boolean appliesToTests() {
        return true;
    }
}
