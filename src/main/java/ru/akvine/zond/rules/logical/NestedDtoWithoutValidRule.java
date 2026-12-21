package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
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
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TestClasses;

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
        return "Сканирует проект и ищет вложенные объекты с ограничениями, на поле которых нет @Valid";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        ValidationRoots roots = new ValidationRoots(sourceFiles);
        ManualDtoChecks manual = new ManualDtoChecks(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sourceFiles) {
            for (ClassOrInterfaceDeclaration type : source.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (!roots.candidate(type) || Annotations.has(type, ENTITY) || TestClasses.isInside(type)) {
                    continue;
                }
                for (FieldDeclaration field : type.getFields()) {
                    if (field.isStatic()) {
                        continue;
                    }
                    for (VariableDeclarator member : field.getVariables()) {
                        for (ClassOrInterfaceType target : member.getType().findAll(ClassOrInterfaceType.class)) {
                            ClassOrInterfaceDeclaration nested = classes.resolve(target).orElse(null);
                            if (nested == null || !ValidationRoots.constrained(nested)
                                    || ValidationRoots.cascaded(type, field, member, target)
                                    || manual.covers(roots.entries(type), type, member.getNameAsString(), nested)) {
                                continue;
                            }
                            violations.add(finding(source, field, member, type, nested, roots.conditional(type)));
                            break;
                        }
                    }
                }
            }
        }
        return violations;
    }

    private Violation finding(SourceFile source, FieldDeclaration field, VariableDeclarator member,
                              ClassOrInterfaceDeclaration type, ClassOrInterfaceDeclaration nested, boolean conditional) {
        String description = "Поле '" + member.getNameAsString() + "' класса '" + type.getNameAsString()
                + "' без @Valid, в '" + nested.getNameAsString() + "' есть ограничения. ";
        if (conditional) {
            String advice = Annotations.has(type, "JmixEntity")
                    ? "Проверьте границы валидации связи с учётом загрузки сущностей."
                    : "Сначала проверьте, включена ли валидация внешнего объекта и всех промежуточных полей.";
            return violation(source, field, description + advice).withConfidence(Confidence.SUSPICION);
        }
        return violation(source, field, description + "При валидации внешнего объекта вложенные ограничения"
                + " автоматически не проверяются. Укажите @Valid, если их нужно применить.");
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
