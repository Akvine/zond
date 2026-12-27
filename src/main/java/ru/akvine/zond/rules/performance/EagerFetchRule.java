package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.JpaEntities;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class EagerFetchRule extends AbstractRule {
    private static final String FETCH = "fetch";
    private static final String EAGER = "EAGER";

    // У этих связей EAGER действует по умолчанию, если fetch не указан
    private static final Set<String> EAGER_BY_DEFAULT = Set.of("ManyToOne", "OneToOne");

    @Override
    public String code() {
        return RuleCodes.EAGER_FETCH_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет связи с FetchType.EAGER, заданным явно или действующим по умолчанию";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (AnnotationExpr annotation : sourceFile.nodesOf(AnnotationExpr.class)) {
            String name = annotation.getName().getIdentifier();
            if (!JpaEntities.RELATION_ANNOTATIONS.contains(name) || !JpaEntities.persistenceAnnotation(annotation)) {
                continue;
            }

            Optional<Expression> fetch = findFetch(annotation);
            if (fetch.filter(value -> value.toString().equals(EAGER) || value.toString().endsWith("." + EAGER)).isPresent()) {
                violations.add(report(sourceFile, annotation, "@" + name + " с FetchType.EAGER."));
            } else if (fetch.isEmpty() && EAGER_BY_DEFAULT.contains(name)) {
                violations.add(report(sourceFile, annotation, "@" + name + " без fetch. В JPA по умолчанию действует FetchType.EAGER."));
            }
        }
        return violations;
    }

    private Violation report(SourceFile file, AnnotationExpr annotation, String description) {
        if (ExecutionSources.test(file)) {
            return violation(file, annotation, description
                    + " Это тестовая модель. Проверьте, применяет ли тестовый маппер стратегию загрузки JPA.")
                    .withConfidence(Confidence.SUSPICION);
        }
        return violation(file, annotation, description + " Проверьте план загрузки и число запросов при чтении списка."
                + " Если связь редко нужна, рассмотрите FetchType.LAZY с явной загрузкой в нужных запросах.");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    private Optional<Expression> findFetch(AnnotationExpr annotation) {
        if (!annotation.isNormalAnnotationExpr()) {
            return Optional.empty();
        }
        return annotation.asNormalAnnotationExpr().getPairs().stream()
                .filter(pair -> FETCH.equals(pair.getNameAsString()))
                .map(pair -> pair.getValue())
                .findFirst();
    }
}
