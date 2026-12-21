package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.JpaEntities;
import ru.akvine.zond.rules.support.LombokEntityMethods;

import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class EntityWithDataRule extends AbstractRule {
    private static final String DATA = "Data";

    @Override
    public String code() {
        return RuleCodes.ENTITY_WITH_DATA_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет JPA-сущности с аннотацией Lombok @Data";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return JpaEntities.findEntities(sourceFile).stream()
                .filter(entity -> Annotations.has(entity, DATA))
                .map(entity -> problem(sourceFile, entity))
                .flatMap(Optional::stream)
                .toList();
    }

    private Optional<Violation> problem(SourceFile file, ClassOrInterfaceDeclaration entity) {
        Set<String> equality = LombokEntityMethods.includedRelations(entity, LombokEntityMethods.EQUALITY);
        Set<String> output = LombokEntityMethods.includedRelations(entity, LombokEntityMethods.STRING);
        String title = "@Data на сущности '" + entity.getNameAsString() + "'. ";
        if (!equality.isEmpty() || !output.isEmpty()) {
            String comparison = equality.isEmpty() ? "" : "В equals/hashCode входят связи ("
                    + String.join(", ", equality) + "). ";
            String printing = output.isEmpty() ? "" : "В toString входят связи (" + String.join(", ", output) + "). ";
            return Optional.of(violation(file, entity, title + comparison + printing
                    + "Возможны дополнительные загрузки и рекурсия. Исключите связи из указанных методов."));
        }
        if (!LombokEntityMethods.generated(entity, LombokEntityMethods.EQUALITY)) {
            return Optional.empty();
        }
        return Optional.of(violation(file, entity, title
                + "Проверьте, могут ли измениться поля, участвующие в hashCode, пока объект служит ключом"
                + " HashMap или находится в HashSet. Для сравнения используйте стабильный ключ.")
                .withConfidence(Confidence.SUSPICION));
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
