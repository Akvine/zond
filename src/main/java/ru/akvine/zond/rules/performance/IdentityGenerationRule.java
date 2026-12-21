package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.RejectedTestModels;

import java.util.List;
import java.util.Set;

@Component
public class IdentityGenerationRule extends AbstractRule {
    private static final String GENERATED_VALUE = "GeneratedValue";
    private static final String IDENTITY = "IDENTITY";

    @Override
    public String code() {
        return RuleCodes.IDENTITY_GENERATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет идентификаторы со стратегией GenerationType.IDENTITY";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(AnnotationExpr.class).stream()
                .filter(annotation -> GENERATED_VALUE.equals(annotation.getName().getIdentifier()))
                .filter(this::identity)
                .filter(annotation -> annotation.findAncestor(ClassOrInterfaceDeclaration.class)
                        .filter(type -> RejectedTestModels.onlyInNegativeAssertions(sourceFile, type)).isEmpty())
                .map(annotation -> report(sourceFile, annotation))
                .toList();
    }

    private boolean identity(AnnotationExpr annotation) {
        return AnnotationValues.expressions(annotation, Set.of("strategy")).stream()
                .anyMatch(value -> value.isNameExpr() && value.asNameExpr().getNameAsString().equals(IDENTITY)
                        || value.isFieldAccessExpr() && value.asFieldAccessExpr().getNameAsString().equals(IDENTITY));
    }

    private Violation report(SourceFile file, AnnotationExpr annotation) {
        if (ExecutionSources.test(file)) {
            return violation(file, annotation, "Тестовая модель использует GenerationType.IDENTITY."
                    + " Если измеряется производительность вставки, проверьте поддержку генерации ключей выбранным провайдером.")
                    .withConfidence(Confidence.SUSPICION);
        }
        return violation(file, annotation, "GenerationType.IDENTITY требует получения ключа после вставки."
                + " При массовой записи проверьте, поддерживает ли используемый ORM пакетную вставку с этой стратегией.");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
