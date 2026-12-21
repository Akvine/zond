package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.MethodSignatures;

import java.util.List;

@Component
public class TooManyParametersRule extends AbstractRule {
    private static final RuleParameter MAX_PARAMETERS =
            new RuleParameter("max-parameters", 4, "Допустимое число параметров метода");
    private static final String OVERRIDE = "Override";

    @Override
    public List<RuleParameter> parameters() {
        return List.of(MAX_PARAMETERS);
    }

    @Override
    public String code() {
        return RuleCodes.TOO_MANY_PARAMETERS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет методы, у которых больше " + value(MAX_PARAMETERS) + " параметров";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        // У переопределенного метода сигнатуру диктует интерфейс или родительский класс
        return sourceFile.nodesOf(MethodDeclaration.class).stream()
                .filter(method -> method.getParameters().size() > value(MAX_PARAMETERS))
                .filter(method -> !Annotations.has(method, OVERRIDE) && !MethodSignatures.inherited(method))
                .map(method -> report(sourceFile, method))
                .toList();
    }

    private Violation report(SourceFile file, MethodDeclaration method) {
        String text = "У метода '" + method.getNameAsString() + "' " + method.getParameters().size()
                + " параметров при допустимых " + value(MAX_PARAMETERS) + ". ";
        if (Annotations.has(method, "Bean")) {
            return violation(file, method, text + "Зависимости фабрики разрешает Spring."
                    + " Проверьте, относятся ли параметры конфигурации к одной группе свойств.")
                    .withConfidence(Confidence.SUSPICION);
        }
        if (Mappings.find(method).isPresent()) {
            return violation(file, method, text + "Параметры относятся к HTTP-контракту. Если это совместимо с API,"
                    + " рассмотрите отдельную модель параметров запроса.")
                    .withConfidence(Confidence.SUSPICION);
        }
        return violation(file, method, text + "Чтобы снизить риск перестановки аргументов,"
                + " рассмотрите объединение связанных параметров в объект.");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }
}
