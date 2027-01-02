package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Индекс по именам и псевдонимам. Активность кандидата определяется в окружении вызывающего кода. */
public final class NamedBeans {
    private final Map<String, List<Registration>> declarations = new HashMap<>();

    public record Registration(ClassOrInterfaceDeclaration component, MethodDeclaration method) {
    }

    public NamedBeans(ProjectClasses classes) {
        for (ClassOrInterfaceDeclaration owner : classes.all()) {
            if (!SpringBeans.isBean(owner)) {
                continue;
            }
            if (!owner.isAbstract()) {
                add(SpringBeans.componentName(owner, classes), new Registration(owner, null));
            }
            for (MethodDeclaration method : owner.getMethods()) {
                if (!Annotations.has(method, "Bean")) {
                    continue;
                }
                List<String> aliases = Annotations.find(method, "Bean")
                        .map(annotation -> AnnotationValues.keys(annotation, Set.of("name", "value"), classes))
                        .orElse(List.of());
                Registration registration = new Registration(owner, method);
                if (aliases.isEmpty()) {
                    add(method.getNameAsString(), registration);
                } else {
                    aliases.stream().distinct().forEach(name -> add(name, registration));
                }
            }
        }
    }

    public void add(String name, Registration registration) {
        declarations.computeIfAbsent(name, ignored -> new ArrayList<>()).add(registration);
    }

    public BeanAcquisition.Binding resolve(MethodCallExpr site, String name, ProjectClasses classes,
                                           SpringBeans.Factories factories) {
        SpringConditions conditions = SpringConditions.forNode(site);
        Registration chosen = null;
        for (Registration candidate : declarations.getOrDefault(name, List.of())) {
            if (!ExecutionSources.test(site) && ExecutionSources.test(candidate.component())
                    || conditions.match(candidate.component()) == SpringConditions.Match.NO
                    || candidate.method() != null && conditions.match(candidate.method()) == SpringConditions.Match.NO) {
                continue;
            }
            if (chosen != null) {
                return null;
            }
            chosen = candidate;
        }
        if (chosen == null) {
            return null;
        }
        MethodDeclaration factory = chosen.method();
        if (factory == null) {
            return BeanAcquisition.binding(chosen.component(), chosen.component(), null);
        }
        ClassOrInterfaceDeclaration product = factories.product(factory, classes).orElseGet(() ->
                factory.getType() instanceof ClassOrInterfaceType type ? classes.resolve(type).orElse(null) : null);
        return product == null ? null : BeanAcquisition.binding(product, factory, factory);
    }
}
