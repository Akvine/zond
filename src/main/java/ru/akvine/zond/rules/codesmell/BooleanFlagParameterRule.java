package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.BooleanParameterUses;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodSignatures;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class BooleanFlagParameterRule extends AbstractRule implements ProjectRule {
    private static final String OVERRIDE = "Override";
    private static final Set<String> BOOLEAN_TYPES = Set.of("boolean", "Boolean");

    @Override
    public String code() {
        return RuleCodes.BOOLEAN_FLAG_PARAMETER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет методы с параметром-флагом boolean среди других параметров";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        BooleanParameterUses uses = new BooleanParameterUses(sourceFiles);
        return sourceFiles.stream().flatMap(file -> check(file, uses).stream()).toList();
    }

    private List<Violation> check(SourceFile sourceFile, BooleanParameterUses uses) {
        List<Violation> violations = new ArrayList<>();
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            // Единственный boolean-параметр - это сеттер или переключатель: setActive(true) читается ясно.
            // Приватные методы и переопределенные не трогаем
            if (method.getParameters().size() < 2 || method.isPrivate() || Annotations.has(method, OVERRIDE)) {
                continue;
            }

            List<Parameter> candidates = method.getParameters().stream()
                    .filter(parameter -> !parameter.isVarArgs())
                    .filter(parameter -> BOOLEAN_TYPES.contains(LocalTypes.typeName(parameter.getType()))).toList();
            if (candidates.isEmpty() || MethodSignatures.inherited(method)) {
                continue;
            }
            for (Parameter parameter : candidates) {
                if (!uses.isData(method, parameter)) {
                    String advice = candidates.size() > 1 ? "Объедините связанные параметры в именованные настройки."
                            : "Если параметр выбирает режим, укажите его в имени операции или используйте перечисление.";
                    violations.add(violation(sourceFile, parameter, "Смысл параметра '" + parameter.getNameAsString()
                            + "' в вызове '" + method.getNameAsString() + "' с литералом true или false может быть неясен. "
                            + advice));
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }
}
