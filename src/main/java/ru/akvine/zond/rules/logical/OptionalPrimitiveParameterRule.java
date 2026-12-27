package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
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
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.routes.MappedRoutes;
import ru.akvine.zond.rules.support.routes.RouteParameter;
import ru.akvine.zond.rules.support.routes.RoutePath;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Spring MVC при отсутствии необязательного значения подставляет false для boolean.
 * Для остальных примитивов AbstractNamedValueMethodArgumentResolver.handleNullValue выбрасывает исключение.
 */
@Component
public class OptionalPrimitiveParameterRule extends AbstractRule implements ProjectRule {
    private static final Set<String> REQUEST_VALUES = Set.of(
            "RequestParam", "RequestHeader", "CookieValue", "PathVariable", "MatrixVariable", "RequestAttribute",
            "SessionAttribute");
    private static final String DEFAULT_VALUE = "defaultValue";
    private static final Map<String, String> WRAPPERS = Map.of(
            "int", "Integer", "long", "Long", "double", "Double", "float", "Float",
            "short", "Short", "byte", "Byte", "char", "Character");

    @Override
    public String code() {
        return RuleCodes.OPTIONAL_PRIMITIVE_PARAMETER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет необязательные параметры Spring MVC, для которых примитив не допускает отсутствующего значения";
    }

    // И необязательность, и тип записаны прямо в объявлении параметра
    @Override
    public Confidence confidence() {
        return Confidence.CONFIRMED;
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<Violation> violations = new ArrayList<>();
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        for (SourceFile sourceFile : sourceFiles) {
            checkParameters(sourceFile, classes, violations);
        }
        return violations;
    }

    private void checkParameters(SourceFile sourceFile, ProjectClasses classes, List<Violation> violations) {
        for (Parameter parameter : sourceFile.nodesOf(Parameter.class)) {
            String type = parameter.getType().asString();
            if (!WRAPPERS.containsKey(type)) {
                continue;
            }
            AnnotationExpr source = Annotations.find(parameter, REQUEST_VALUES)
                    .filter(RouteParameter::spring).orElse(null);
            if (source == null || Queries.member(source, DEFAULT_VALUE).isPresent()
                    || !RouteParameter.optional(parameter, source)) {
                continue;
            }
            String details = "";
            if (source.getName().getIdentifier().equals("PathVariable")) {
                Optional<RoutePath> missing = missingAlternative(parameter, source, classes);
                if (missing.isEmpty()) {
                    continue;
                }
                details = " в адресе '" + (missing.get().path().isEmpty() ? "/" : missing.get().path()) + "'";
            }
            violations.add(violation(sourceFile, parameter, "Значение параметра '" + parameter.getNameAsString()
                    + "' может отсутствовать" + details + ". Spring не сможет передать null в примитив " + type
                    + ". Используйте " + WRAPPERS.get(type) + " или гарантируйте наличие значения"));
        }
    }

    private Optional<RoutePath> missingAlternative(Parameter parameter, AnnotationExpr annotation,
                                                   ProjectClasses classes) {
        MethodDeclaration method = parameter.findAncestor(MethodDeclaration.class).orElse(null);
        if (method == null) {
            return Optional.empty();
        }
        return Mappings.find(method).flatMap(mapping -> RouteParameter.name(parameter, annotation, classes)
                .flatMap(name -> MappedRoutes.missing(MappedRoutes.paths(method, mapping, classes), name)));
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
