package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Constraints;
import ru.akvine.zond.rules.support.ValidationConversions;
import ru.akvine.zond.rules.support.ValidationConversions.Conversion;
import ru.akvine.zond.rules.support.ValidationSequences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public final class ValidationGroupDefinitionRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.VALIDATION_GROUP_DEFINITION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет последовательности групп Bean Validation и преобразования групп при каскадной проверке";
    }

    @Override
    public List<Violation> check(SourceFile source) {
        List<Violation> issues = new ArrayList<>();
        ValidationSequences sequences = new ValidationSequences();
        Set<Node> checked = Collections.newSetFromMap(new IdentityHashMap<>());
        for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
            String name = annotation.getName().getIdentifier();
            Node owner = annotation.getParentNode().orElse(null);
            String problem;
            if (name.equals(ValidationSequences.SEQUENCE) && owner instanceof TypeDeclaration<?> type) {
                problem = sequences.problem(type, annotation);
            } else if ((name.equals("ConvertGroup") || name.equals("List") && ValidationConversions.container(annotation))
                    && owner instanceof NodeWithAnnotations<?> member && checked.add(owner)) {
                problem = conversionProblem(member);
            } else {
                continue;
            }
            if (!problem.isEmpty()) {
                issues.add(violation(source, annotation, problem + " Валидатор может отклонить описание проверок"
                        + " с исключением ValidationException."));
            }
        }
        return issues;
    }

    public String conversionProblem(NodeWithAnnotations<?> member) {
        List<Conversion> conversions = ValidationConversions.of(member);
        if (conversions.isEmpty()) {
            return "";
        }
        if (!Constraints.cascaded(member)) {
            return "Преобразование @ConvertGroup требует каскадной проверки @Valid на том же элементе.";
        }
        Set<String> origins = new HashSet<>();
        for (Conversion conversion : conversions) {
            if (!origins.add(conversion.origin())) {
                return "Для одной исходной группы задано несколько @ConvertGroup. Оставьте одно преобразование.";
            }
            if (conversion.source() != null) {
                TypeDeclaration<?> group = ValidationSequences.resolve(conversion.source());
                if (group != null && ValidationSequences.of(group) != null) {
                    return "В from у @ConvertGroup указана последовательность групп. Укажите отдельную группу.";
                }
            }
        }
        return "";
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
