package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.routes.RouteRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class DuplicateEndpointRule extends AbstractRule implements ProjectRule {
    private static final Set<String> CONTROLLERS = Set.of("Controller", "RestController");
    private static final Set<String> CONDITIONAL = Set.of(
            "Profile", "Conditional", "ConditionalOnProperty", "ConditionalOnBean", "ConditionalOnMissingBean",
            "ConditionalOnClass", "ConditionalOnMissingClass", "ConditionalOnExpression",
            "ConditionalOnBooleanProperty", "ConditionalOnWebApplication", "ConditionalOnCloudPlatform");

    @Override
    public String code() {
        return RuleCodes.DUPLICATE_ENDPOINT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет обработчики запросов с одинаковым адресом и HTTP-методом";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        RouteRegistry registry = new RouteRegistry(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile file : sourceFiles) {
            for (ClassOrInterfaceDeclaration type : file.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (!controller(type)) {
                    continue;
                }
                for (MethodDeclaration method : type.getMethods()) {
                    AnnotationExpr mapping = Mappings.find(method).orElse(null);
                    if (mapping == null || Annotations.hasAny(method, CONDITIONAL)) {
                        continue;
                    }
                    String name = type.getNameAsString() + "." + method.getNameAsString();
                    registry.register(file, name, method, mapping).map(this::conflict).ifPresent(violations::add);
                }
            }
        }
        return violations;
    }

    private boolean controller(ClassOrInterfaceDeclaration type) {
        return !type.isInterface() && !type.isAbstract() && !Annotations.hasAny(type, CONDITIONAL)
                && Annotations.find(type, CONTROLLERS).filter(annotation -> AnnotationOrigin.matches(annotation,
                annotation.getName().getIdentifier().equals("Controller") ? "org.springframework.stereotype"
                        : "org.springframework.web.bind.annotation")).isPresent();
    }

    private Violation conflict(RouteRegistry.Conflict conflict) {
        RouteRegistry.Handler current = conflict.current();
        String path = current.path().path().isEmpty() ? "/" : current.path().path();
        String effect = conflict.atStartup() ? "Spring не сможет зарегистрировать оба обработчика при запуске"
                : "При совпадении условий Spring не сможет выбрать обработчик во время запроса";
        return violation(current.file(), current.method(), "Обработчики '" + conflict.previous().name() + "' и '"
                + current.name() + "' отвечают на " + conflict.verb() + " " + path + ". " + effect
                + ". Разделите адреса или условия обработки");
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
