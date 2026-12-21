package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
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
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.SpringBeans;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public class PrototypeInSingletonRule extends AbstractRule implements ProjectRule {
    private static final String SCOPE = "Scope";
    private static final String PROTOTYPE = "prototype";

    private static final Set<String> SCOPED = Set.of("RequestScope", "SessionScope", "ApplicationScope");

    @Override
    public String code() {
        return RuleCodes.PROTOTYPE_IN_SINGLETON_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет prototype-бины, внедренные в singleton напрямую";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        Set<ClassOrInterfaceDeclaration> prototypes = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ClassOrInterfaceDeclaration type : classes.all()) {
            AnnotationExpr scope = Annotations.findEffective(type, Set.of(SCOPE)).orElse(null);
            if (scope != null && isPrototype(scope) && !proxied(scope) && SpringBeans.active(type)) {
                prototypes.add(type);
            }
        }
        List<Violation> violations = new ArrayList<>();
        if (prototypes.isEmpty()) {
            return violations;
        }
        for (ClassOrInterfaceDeclaration type : classes.all()) {
            if (!SpringBeans.active(type) || !isSingleton(type)) {
                continue;
            }
            List<SpringBeans.Dependency> dependencies = SpringBeans.findDependencies(type);
            for (SpringBeans.Dependency dependency : dependencies) {
                if (dependency.deferred()) {
                    continue;
                }
                ClassOrInterfaceDeclaration target = dependency.declaredType().toClassOrInterfaceType()
                        .flatMap(classes::resolve).orElse(null);
                if (target != null && prototypes.contains(target)) {
                    boolean provider = dependencies.stream().anyMatch(other -> other.deferred()
                            && other.declaredType().toClassOrInterfaceType().flatMap(classes::resolve).orElse(null) == target);
                    violations.add(describe(classes.fileOf(type), type, target, provider));
                }
            }
        }
        return violations;
    }

    private Violation describe(SourceFile file, ClassOrInterfaceDeclaration owner, ClassOrInterfaceDeclaration target,
                               boolean provider) {
        String cause = "Prototype-бин '" + target.getNameAsString() + "' внедрён в singleton '"
                + owner.getNameAsString() + "'. При прямом внедрении экземпляр используется повторно.";
        if (provider) {
            return violation(file, owner, cause + " Отложенное получение уже предусмотрено для части обращений."
                    + " Убедитесь, что остальные экземпляры можно разделять между запросами.")
                    .withConfidence(Confidence.SUSPICION);
        }
        boolean finalFields = target.getFields().stream().filter(field -> !field.isStatic()).allMatch(field -> field.isFinal());
        if (finalFields) {
            return violation(file, owner, cause + " Проверьте, требуется ли новый экземпляр для каждой операции."
                    + " Финальные ссылки могут указывать на изменяемые объекты.").withConfidence(Confidence.SUSPICION);
        }
        return violation(file, owner, cause + " Если состояние должно быть изолировано, запрашивайте объект"
                + " через ObjectProvider<" + target.getNameAsString() + "> или @Lookup.");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private boolean isSingleton(ClassOrInterfaceDeclaration type) {
        return !Annotations.hasAny(type, SCOPED) && Annotations.findEffective(type, Set.of(SCOPE))
                .map(scope -> AnnotationValues.expressions(scope, Set.of("value", "scopeName")).stream()
                        .allMatch(value -> value.toString().equals("\"singleton\"") || value.toString().endsWith("SCOPE_SINGLETON")))
                .orElse(true);
    }

    private boolean isPrototype(AnnotationExpr scope) {
        return AnnotationValues.expressions(scope, Set.of("value", "scopeName")).stream()
                .anyMatch(value -> value.isStringLiteralExpr() && value.asStringLiteralExpr().asString().equals(PROTOTYPE)
                        || value.toString().endsWith("SCOPE_PROTOTYPE"));
    }

    private boolean proxied(AnnotationExpr scope) {
        return AnnotationValues.expressions(scope, Set.of("proxyMode")).stream().map(Object::toString)
                .anyMatch(mode -> mode.endsWith("TARGET_CLASS") || mode.endsWith("INTERFACES"));
    }
}
