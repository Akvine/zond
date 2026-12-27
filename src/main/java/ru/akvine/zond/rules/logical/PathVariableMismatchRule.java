package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.routes.MappedRoutes;
import ru.akvine.zond.rules.support.routes.RouteParameter;
import ru.akvine.zond.rules.support.routes.RoutePath;

import java.util.ArrayList;
import java.util.List;

@Component
public class PathVariableMismatchRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.PATH_VARIABLE_MISMATCH_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет @PathVariable, имени которого нет в адресе обработчика";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<Violation> violations = new ArrayList<>();
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        for (SourceFile file : sourceFiles) {
            for (MethodDeclaration method : file.nodesOf(MethodDeclaration.class)) {
                if (method.getParameters().isEmpty()) {
                    continue;
                }
                AnnotationExpr mapping = Mappings.find(method).orElse(null);
                if (mapping != null) {
                    checkParameters(file, method, mapping, classes, violations);
                }
            }
        }
        return violations;
    }

    private void checkParameters(SourceFile file, MethodDeclaration method, AnnotationExpr mapping,
                                 ProjectClasses classes, List<Violation> violations) {
        List<RoutePath> alternatives = MappedRoutes.paths(method, mapping, classes);
        for (Parameter parameter : method.getParameters()) {
            AnnotationExpr annotation = Annotations.find(parameter, "PathVariable")
                    .filter(RouteParameter::spring).orElse(null);
            if (annotation == null || !RouteParameter.required(parameter, annotation)) {
                continue;
            }
            RouteParameter.name(parameter, annotation, classes).ifPresent(name ->
                    MappedRoutes.missing(alternatives, name).ifPresent(path ->
                            violations.add(violation(file, parameter, message(method, name, path)))));
        }
    }

    private String message(MethodDeclaration method, String name, RoutePath path) {
        String address = path.path().isEmpty() ? "/" : path.path();
        return "Обязательная переменная @PathVariable '" + name + "' отсутствует в адресе '" + address
                + "' обработчика '" + method.getNameAsString() + "'. Spring не сможет подставить значение при "
                + "запросе по этому адресу. Исправьте имя или разделите варианты обработчика";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
