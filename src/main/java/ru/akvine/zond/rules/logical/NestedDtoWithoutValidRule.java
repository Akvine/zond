package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValidationProperty;

import java.util.ArrayList;
import java.util.List;

@Component
public class NestedDtoWithoutValidRule extends AbstractRule implements ProjectRule {
    private static final String ENTITY = "Entity";

    @Override
    public String code() {
        return RuleCodes.NESTED_DTO_WITHOUT_VALID_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет вложенные объекты, до которых не доходит каскадная валидация @Valid";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        ValidationRoots roots = new ValidationRoots(sourceFiles);
        ManualDtoChecks manual = new ManualDtoChecks(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sourceFiles) {
            List<TypeDeclaration<?>> types = new ArrayList<>(source.nodesOf(ClassOrInterfaceDeclaration.class));
            types.addAll(source.nodesOf(RecordDeclaration.class));
            for (TypeDeclaration<?> type : types) {
                if (!roots.candidate(type) || Annotations.has(type, ENTITY) || TestClasses.isInside(type)) {
                    continue;
                }
                for (ValidationProperty property : roots.properties(type)) {
                    for (ValidationProperty.Target target : roots.targets(property)) {
                        if (target.cascaded()) {
                            continue;
                        }
                        ValidationRoots.Route route = roots.affected(property, target);
                        TypeDeclaration<?> nested = target.declaration();
                        if (route == null || type instanceof ClassOrInterfaceDeclaration owner
                                && nested instanceof ClassOrInterfaceDeclaration child
                                && manual.covers(roots.entries(type), owner, property.name(), child)) {
                            continue;
                        }
                        violations.add(finding(source, property, target, !route.active()));
                        break;
                    }
                }
            }
        }
        return violations;
    }

    public Violation finding(SourceFile source, ValidationProperty property,
                             ValidationProperty.Target target, boolean conditional) {
        TypeDeclaration<?> type = property.owner();
        String description = "Для поля '" + property.name() + "' класса '" + type.getNameAsString()
                + "' не задана каскадная проверка, в '" + target.declaration().getNameAsString()
                + "' есть ограничения. ";
        if (conditional) {
            String advice = Annotations.has(type, "JmixEntity")
                    ? "Проверьте границы валидации связи с учётом загрузки сущностей."
                    : "Сначала проверьте, включена ли валидация внешнего объекта и всех промежуточных полей.";
            return violation(source, property.location(), description + advice).withConfidence(Confidence.SUSPICION);
        }
        return violation(source, property.location(), description + "Добавьте @Valid к " + property.position(target)
                + ", если эти ограничения нужно применять при проверке внешнего объекта.");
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
