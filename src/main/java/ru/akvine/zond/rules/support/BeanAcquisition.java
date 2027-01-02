package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Привязывает явное получение бина к созданию нового экземпляра в конкретном контексте Spring. */
public final class BeanAcquisition {
    private static final Set<String> CONTEXTS = Set.of("BeanFactory", "ApplicationContext",
            "ConfigurableApplicationContext", "ListableBeanFactory", "GenericApplicationContext",
            "ConfigurableBeanFactory", "DefaultListableBeanFactory", "AutowireCapableBeanFactory");
    private static final Set<String> PROVIDERS = Set.of("Provider", "ObjectProvider", "ObjectFactory");
    private static final int MAX_CANDIDATES = 128;

    private BeanAcquisition() {
    }

    public record Binding(TypeDeclaration<?> owner, NodeWithAnnotations<?> registration, List<MethodDeclaration> startup,
                          List<MethodDeclaration> repeated) {
        public boolean prototype() {
            return BeanScopes.isPrototype(registration);
        }

        public boolean singleton() {
            return !BeanScopes.isShortLived(registration);
        }
    }

    public static boolean lookup(MethodCallExpr site) {
        return switch (site.getNameAsString()) {
            case "getBean" -> !site.getArguments().isEmpty();
            case "getObject", "getIfAvailable", "getIfUnique", "get" -> site.getScope().isPresent()
                    && site.getArguments().isEmpty();
            default -> false;
        };
    }

    public static boolean matches(Expression scope, Set<String> supported) {
        String name = LocalTypes.typeOf(scope).orElse("");
        if (!supported.contains(name)) {
            return false;
        }
        String namespace = switch (name) {
            case "ApplicationContext", "ConfigurableApplicationContext" -> "org.springframework.context.";
            case "GenericApplicationContext" -> "org.springframework.context.support.";
            case "DefaultListableBeanFactory" -> "org.springframework.beans.factory.support.";
            case "ConfigurableBeanFactory", "AutowireCapableBeanFactory" -> "org.springframework.beans.factory.config.";
            case "Provider" -> "jakarta.inject.";
            default -> "org.springframework.beans.factory.";
        };
        return LibraryTypes.isType(scope, namespace + name)
                || name.equals("Provider") && LibraryTypes.isType(scope, "javax.inject.Provider");
    }

    public static ClassOrInterfaceType request(MethodCallExpr site) {
        if (!lookup(site)) {
            return null;
        }
        Expression scope = site.getScope().orElse(null);
        if (site.getNameAsString().equals("getBean")) {
            return serviceClass(site, false);
        }
        if (scope == null || !matches(scope, PROVIDERS)) {
            return null;
        }
        Type argument = LibraryTypes.declared(scope).flatMap(type -> LibraryTypes.argument(type, 0)).orElse(null);
        return argument instanceof ClassOrInterfaceType type ? type : null;
    }

    public static ClassOrInterfaceType serviceClass(MethodCallExpr site, boolean allowBound) {
        if (!site.getNameAsString().equals("getBean") || site.getArguments().isEmpty()
                || site.getScope().isEmpty() || !matches(site.getScope().get(), CONTEXTS)) {
            return null;
        }
        Expression first = site.getArgument(0);
        ClassOrInterfaceType exact = ClassTokens.literal(first);
        if (exact != null) {
            return exact;
        }
        boolean named = site.getArguments().size() == 2 && (ConstantValues.evaluate(first)
                .filter(String.class::isInstance).isPresent() || LibraryTypes.isType(first, "java.lang.String"));
        if (named) {
            return ClassTokens.literal(site.getArgument(1));
        }
        return allowBound ? ClassTokens.bound(first) : null;
    }

    public static String beanName(MethodCallExpr site) {
        if (!site.getNameAsString().equals("getBean") || site.getArguments().isEmpty() || site.getArgument(0).isClassExpr()) {
            return null;
        }
        return ConstantValues.evaluate(site.getArgument(0)).filter(String.class::isInstance)
                .map(String.class::cast).orElse(null);
    }

    public static Binding resolve(MethodCallExpr site, ProjectClasses classes, SpringBeans.Factories factories) {
        String lookupName = beanName(site);
        if (lookupName != null && site.getArguments().size() == 1) {
            if (site.getScope().isEmpty() || !matches(site.getScope().get(), CONTEXTS)) {
                return null;
            }
            boolean dereference = lookupName.startsWith("&");
            Binding binding = factories.named(classes).resolve(site, dereference ? lookupName.substring(1) : lookupName, classes, factories);
            if (binding != null && dereference) {
                return new Binding(binding.owner(), binding.registration(), binding.startup(),
                        binding.prototype() ? binding.startup() : List.of());
            }
            return binding;
        }
        ClassOrInterfaceType requested = request(site);
        TypeDeclaration<?> contract = requested == null ? null : classes.resolveType(requested).orElse(null);
        if (contract == null) {
            return null;
        }
        String qualifier = null;
        if (lookupName != null) {
            qualifier = lookupName;
        } else if (site.getScope().isPresent()) {
            SpringBeans.InjectionPoint point = SpringBeans.injectionPoint(site.getScope().orElseThrow()).orElse(null);
            if (point != null) {
                qualifier = SpringBeans.annotationName(point.annotations(), Set.of("Qualifier", "Named"), classes)
                        .orElse(null);
            }
        }
        SpringConditions conditions = SpringConditions.forNode(site);
        List<Binding> matches = new ArrayList<>();
        Set<TypeDeclaration<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<TypeDeclaration<?>> queue = new ArrayDeque<>();
        queue.add(contract);
        while (!queue.isEmpty()) {
            TypeDeclaration<?> type = queue.removeFirst();
            if (!seen.add(type)) {
                continue;
            }
            if (seen.size() > MAX_CANDIDATES) {
                return null;
            }
            queue.addAll(classes.hierarchy().children(type));
            if (type instanceof ClassOrInterfaceDeclaration component && !component.isAbstract()
                    && SpringBeans.isBean(component) && conditions.match(component) != SpringConditions.Match.NO) {
                String name = SpringBeans.componentName(component, classes);
                if (qualifier == null || qualifier.equals(name)
                        || SpringBeans.annotationName(component, Set.of("Qualifier"), classes).filter(qualifier::equals).isPresent()) {
                    matches.add(binding(type, component, null));
                }
            }
            for (MethodDeclaration factory : factories.producing(type.getNameAsString())) {
                if (ExecutionSources.test(factory) && !ExecutionSources.test(site)
                        || !(factory.getType() instanceof ClassOrInterfaceType result)
                        || classes.resolveType(result).orElse(null) != type
                        || conditions.match(factory) == SpringConditions.Match.NO
                        || factory.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration config
                        && conditions.match(config) == SpringConditions.Match.NO) {
                    continue;
                }
                List<String> names = Annotations.find(factory, "Bean")
                        .map(annotation -> AnnotationValues.keys(annotation, Set.of("name", "value"), classes))
                        .orElse(List.of());
                if (qualifier != null && !(names.isEmpty() ? qualifier.equals(factory.getNameAsString())
                        : names.contains(qualifier))) {
                    continue;
                }
                TypeDeclaration<?> product = factories.product(factory, classes).orElse(null);
                matches.add(binding(product == null ? type : product, factory, factory));
            }
        }
        if (matches.size() > 1) {
            List<Binding> primary = matches.stream().filter(binding -> Annotations.has(binding.registration(), "Primary"))
                    .toList();
            return primary.size() == 1 && conditions.match(primary.getFirst().registration()) == SpringConditions.Match.YES
                    ? primary.getFirst() : null;
        }
        return matches.isEmpty() ? null : matches.getFirst();
    }

    public static Binding binding(TypeDeclaration<?> product, NodeWithAnnotations<?> registration,
                                  MethodDeclaration factory) {
        List<MethodDeclaration> methods = new ArrayList<>();
        if (factory != null) {
            methods.add(factory);
        }
        String init = factory == null ? "" : Evidence.annotation(factory, "Bean", "initMethod");
        for (MethodDeclaration method : product.getMethods()) {
            if (method.isStatic() || !method.getParameters().isEmpty() || method.getBody().isEmpty()) {
                continue;
            }
            if (Annotations.has(method, "PostConstruct") || method.getNameAsString().equals(init)
                    || method.getNameAsString().equals("afterPropertiesSet") && Lifecycle.isCallback(method)) {
                methods.add(method);
            }
        }
        List<MethodDeclaration> startup = List.copyOf(methods);
        boolean prototype = BeanScopes.isPrototype(registration);
        List<MethodDeclaration> repeated = prototype ? new ArrayList<>(methods) : new ArrayList<>();
        if (product instanceof ClassOrInterfaceDeclaration type && factoryBean(type)
                && (prototype || constantFlag(type, "isSingleton", false) || constantFlag(type, "isPrototype", true))) {
            for (MethodDeclaration method : product.getMethodsByName("getObject")) {
                if (!method.isStatic() && method.getParameters().isEmpty() && method.getBody().isPresent()) {
                    repeated.add(method);
                }
            }
        }
        return new Binding(product, registration, startup, List.copyOf(repeated));
    }

    public static boolean factoryBean(ClassOrInterfaceDeclaration owner) {
        for (ClassOrInterfaceType type : owner.getImplementedTypes()) {
            if (LibraryTypes.isType(type, "org.springframework.beans.factory.FactoryBean")
                    || LibraryTypes.isType(type, "org.springframework.beans.factory.SmartFactoryBean")) {
                return true;
            }
        }
        return false;
    }

    public static boolean constantFlag(ClassOrInterfaceDeclaration owner, String name, boolean expected) {
        for (MethodDeclaration method : owner.getMethodsByName(name)) {
            if (method.getBody().isEmpty() || !method.getParameters().isEmpty() || method.isStatic()) {
                continue;
            }
            List<ReturnStmt> returns = method.getBody().get().findAll(ReturnStmt.class,
                    statement -> !Nodes.isInNestedScope(statement, method));
            return !returns.isEmpty() && returns.stream().allMatch(statement -> statement.getExpression()
                    .flatMap(ConstantValues::condition).filter(flag -> flag == expected).isPresent());
        }
        return false;
    }
}
