package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.AnnotationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ExecutionSources;

import java.util.List;

@Component
public class EnumeratedOrdinalRule extends AbstractRule {
    private static final String ENUMERATED = "Enumerated";
    private static final String ORDINAL = "ORDINAL";

    @Override
    public String code() {
        return RuleCodes.ENUMERATED_ORDINAL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет enum-поля сущностей, которые хранятся по порядковому номеру";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(AnnotationExpr.class).stream()
                .filter(annotation -> ENUMERATED.equals(annotation.getName().getIdentifier()))
                .filter(this::isOrdinal)
                .map(annotation -> report(sourceFile, annotation))
                .toList();
    }

    private Violation report(SourceFile file, AnnotationExpr annotation) {
        String title = "'" + annotation + "' задаёт хранение enum по порядковому номеру. ";
        if (ExecutionSources.test(file)) {
            return violation(file, annotation, title + "Проверьте, что это ожидаемое поведение тестового маппера.")
                    .withConfidence(Confidence.SUSPICION);
        }
        return violation(file, annotation, title
                + "Перестановка или вставка значений в середину списка может изменить смысл сохранённых данных."
                + " При переходе на EnumType.STRING предусмотрите миграцию.");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // @Enumerated без значения - это тоже ORDINAL, он используется по умолчанию
    private boolean isOrdinal(AnnotationExpr annotation) {
        if (annotation.isNormalAnnotationExpr() && annotation.asNormalAnnotationExpr().getPairs().isEmpty()) {
            return true;
        }
        return annotation.isMarkerAnnotationExpr() || annotation.toString().contains(ORDINAL);
    }
}
