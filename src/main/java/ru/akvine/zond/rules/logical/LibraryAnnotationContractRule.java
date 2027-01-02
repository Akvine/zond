package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.AnnotationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.loaders.LibraryApi;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.flow.BytecodeContracts;
import ru.akvine.zond.rules.support.LibraryAnnotations;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

@Component
public final class LibraryAnnotationContractRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.LIBRARY_ANNOTATION_CONTRACT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет параметры аннотаций по версии библиотеки в текущем модуле";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public List<Violation> check(SourceFile source) {
        if (!source.unit().containsData(BytecodeContracts.KEY)) {
            return List.of();
        }
        List<Violation> findings = new ArrayList<>();
        for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
            LibraryApi.Annotation api = LibraryAnnotations.contract(annotation).orElse(null);
            if (api == null) {
                continue;
            }
            Set<String> supplied = LibraryAnnotations.arguments(annotation);
            if (api.members().containsAll(supplied) && supplied.containsAll(api.required())) {
                continue;
            }
            String version = api.version().map(value -> " версии " + value).orElse("");
            String reason = differences(supplied, api.members(), "Не поддерживаются параметры")
                    + differences(api.required(), supplied, "Пропущены обязательные параметры");
            findings.add(violation(source, annotation, "Аннотация @" + api.name()
                    + " не соответствует API подключённой библиотеки" + version + "." + reason));
        }
        return findings;
    }

    public String differences(Set<String> names, Set<String> available, String message) {
        Set<String> missing = new TreeSet<>(names);
        missing.removeAll(available);
        return missing.isEmpty() ? "" : " " + message + " " + String.join(", ", missing) + ".";
    }
}
