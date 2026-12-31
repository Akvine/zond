package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.BeanScopes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.SpringBeans;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Для prototype важно число запросов к контейнеру. Внедрение в singleton само по себе однократно. */
public final class MapperBeans {
    private static final Set<String> CONTEXTS = Set.of("ApplicationContext", "ConfigurableApplicationContext",
            "GenericApplicationContext", "AnnotationConfigApplicationContext", "WebApplicationContext",
            "BeanFactory", "ListableBeanFactory", "ConfigurableBeanFactory", "ConfigurableListableBeanFactory");
    private static final Set<String> PROVIDER_CALLS = Set.of("getObject", "getIfAvailable", "getIfUnique");
    private final ProjectClasses classes;
    private final List<Lookup> requests = new ArrayList<>();

    public record Lookup(MethodCallExpr site, Type product, String name, List<TypeDeclaration<?>> configurations) {
        public boolean accepts(TypeDeclaration<?> owner) {
            return configurations.isEmpty() || configurations.stream().anyMatch(type -> type == owner);
        }
    }

    public MapperBeans(List<SourceFile> files, RepeatedExecutions executions) {
        classes = ProjectClasses.of(files);
        for (SourceFile source : files) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (call.getScope().isEmpty() || !call.getNameAsString().equals("getBean")
                        && !PROVIDER_CALLS.contains(call.getNameAsString())) {
                    continue;
                }
                Lookup lookup = lookup(call);
                if (lookup != null && RepeatedExecutions.active(call)
                        && (executions.repeated(call) || executions.throughCaller(call).isPresent())) {
                    requests.add(lookup);
                }
            }
        }
    }

    public MapperLifetime.Use repeated(MethodDeclaration factory, TypeDeclaration<?> owner, boolean prototype) {
        List<String> names = Annotations.find(factory, "Bean")
                .map(bean -> AnnotationValues.keys(bean, Set.of("value", "name"), classes)).orElse(List.of());
        if (names.isEmpty()) {
            names = List.of(factory.getNameAsString());
        }
        String type = LocalTypes.typeName(factory.getType());
        for (Lookup lookup : requests) {
            if (!lookup.accepts(owner)) {
                continue;
            }
            Type requested = lookup.product();
            ClassOrInterfaceDeclaration consumer = resolve(requested);
            if (consumer == owner && lookup.site().getParentNode().orElse(null) instanceof MethodCallExpr invocation
                    && invocation.getScope().orElse(null) == lookup.site()
                    && invocation.getNameAsString().equals(factory.getNameAsString())
                    && invocation.getArguments().size() == factory.getParameters().size()) {
                return new MapperLifetime.Use(MapperLifetime.Frequency.ELEMENT, invocation, true);
            }
            if (!prototype || lookup.name() != null && !names.contains(lookup.name())) {
                continue;
            }
            if (requested == null || LocalTypes.typeName(requested).equals(type)
                    || consumer != null && BeanScopes.isPrototype(consumer)
                    && SpringBeans.findDependencies(consumer).stream()
                    .anyMatch(dependency -> !dependency.deferred() && type.equals(dependency.type()))) {
                return new MapperLifetime.Use(MapperLifetime.Frequency.ELEMENT, lookup.site(), false);
            }
        }
        return null;
    }

    public Lookup lookup(MethodCallExpr call) {
        Expression receiver = LocalTypes.initialExpression(call.getScope().orElseThrow());
        if (call.getNameAsString().equals("getBean")) {
            return requested(call, call);
        }
        if (receiver instanceof MethodCallExpr provider && provider.getNameAsString().equals("getBeanProvider")) {
            return requested(call, provider);
        }
        Type declared = LibraryTypes.declared(receiver).orElse(null);
        List<TypeDeclaration<?>> registrations = List.of();
        if (receiver instanceof FieldAccessExpr access && access.getScope() instanceof MethodCallExpr bean
                && bean.getNameAsString().equals("getBean")) {
            Lookup holder = requested(bean, bean);
            ClassOrInterfaceDeclaration consumer = holder == null ? null : resolve(holder.product());
            if (consumer != null) {
                registrations = holder.configurations();
                declared = consumer.getFieldByName(access.getNameAsString()).stream()
                        .flatMap(field -> field.getVariables().stream())
                        .filter(variable -> variable.getNameAsString().equals(access.getNameAsString()))
                        .map(variable -> variable.getType()).findFirst().orElse(null);
            }
        }
        if (declared != null && (LibraryTypes.compatible(declared, "org.springframework.beans.factory.ObjectProvider")
                || LibraryTypes.compatible(declared, "org.springframework.beans.factory.ObjectFactory"))) {
            Type product = LibraryTypes.argument(declared, 0).orElse(null);
            if (product != null) {
                return new Lookup(call, product, null, registrations);
            }
        }
        return null;
    }

    public Lookup requested(MethodCallExpr site, MethodCallExpr query) {
        if (query.getScope().isEmpty() || query.getArguments().isEmpty()) {
            return null;
        }
        Expression source = LocalTypes.initialExpression(query.getScope().get());
        if (!context(source) && !context(query.getScope().get())) {
            return null;
        }
        Expression first = LocalTypes.initialExpression(query.getArgument(0));
        String name = AnnotationValues.text(first, classes).orElse(null);
        Type type = first instanceof ClassExpr literal ? literal.getType() : null;
        if (name != null && query.getArguments().size() > 1 && query.getArgument(1) instanceof ClassExpr literal) {
            type = literal.getType();
        }
        if (type == null && name == null) {
            return null;
        }
        List<TypeDeclaration<?>> registrations = new ArrayList<>();
        if (source instanceof ObjectCreationExpr context) {
            for (Expression argument : context.getArguments()) {
                if (argument instanceof ClassExpr literal) {
                    ClassOrInterfaceDeclaration configuration = resolve(literal.getType());
                    if (configuration != null && Annotations.has(configuration, "Configuration")) {
                        registrations.add(configuration);
                    }
                }
            }
        }
        return new Lookup(site, type, name, registrations);
    }

    public static boolean context(Expression receiver) {
        String name = LocalTypes.typeOf(receiver).orElse("");
        if (!CONTEXTS.contains(name)) {
            return false;
        }
        String namespace = switch (name) {
            case "AnnotationConfigApplicationContext" -> "context.annotation";
            case "GenericApplicationContext" -> "context.support";
            case "WebApplicationContext" -> "web.context";
            case "BeanFactory", "ListableBeanFactory" -> "beans.factory";
            case "ConfigurableBeanFactory", "ConfigurableListableBeanFactory" -> "beans.factory.config";
            default -> "context";
        };
        return LibraryTypes.compatible(receiver, name, "org.springframework." + namespace + "." + name);
    }

    public ClassOrInterfaceDeclaration resolve(Type type) {
        return type != null && type.isClassOrInterfaceType()
                ? classes.resolve(type.asClassOrInterfaceType()).orElse(null) : null;
    }
}
