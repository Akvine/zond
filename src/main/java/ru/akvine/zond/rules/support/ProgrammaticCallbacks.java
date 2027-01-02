package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Строка с именем обработчика относится к определённому экземпляру и типу регистрации. */
public final class ProgrammaticCallbacks {
    private static final String BUILDER = "org.springframework.beans.factory.support.BeanDefinitionBuilder";
    private static final Set<String> DEFINITIONS = Set.of("RootBeanDefinition", "GenericBeanDefinition");
    private static final Set<String> INVOKERS = Set.of("org.springframework.scheduling.support.MethodInvokingRunnable",
            "org.springframework.scheduling.quartz.MethodInvokingJobDetailFactoryBean",
            "org.springframework.beans.factory.config.MethodInvokingFactoryBean");

    private ProgrammaticCallbacks() {
    }

    public static boolean registers(String name) {
        return name.equals("setInitMethodName") || name.equals("setDestroyMethodName")
                || name.equals("setTargetMethod") || name.equals("setStaticMethod");
    }

    public static List<MethodDeclaration> targets(MethodCallExpr site) {
        if (site.getArguments().size() != 1 || site.getScope().isEmpty()) {
            return List.of();
        }
        String method = QueryTexts.constant(site.getArgument(0)).orElse("");
        if (method.isBlank()) {
            return List.of();
        }
        Expression scope = site.getScope().orElseThrow();
        boolean staticMethod = site.getNameAsString().equals("setStaticMethod");
        TypeDeclaration<?> target;
        if (staticMethod || site.getNameAsString().equals("setTargetMethod")) {
            if (INVOKERS.stream().noneMatch(type -> LibraryTypes.isType(scope, type))) {
                return List.of();
            }
            if (staticMethod) {
                int split = method.lastIndexOf('.');
                if (split <= 0) {
                    return List.of();
                }
                target = ProjectDeclarations.of(site).find(method.substring(0, split).replace('$', '.'), site).orElse(null);
                method = method.substring(split + 1);
            } else {
                target = configuredTarget(site, scope);
            }
        } else {
            target = definition(LocalTypes.initialExpression(scope), 12);
            if (target == null && DEFINITIONS.stream().anyMatch(type ->
                    LibraryTypes.isType(scope, "org.springframework.beans.factory.support." + type))) {
                target = configuredTarget(site, scope);
            }
        }
        if (target == null) {
            return List.of();
        }
        List<MethodDeclaration> matches = new ArrayList<>();
        for (MethodDeclaration candidate : VisibleMethods.of(target, method)) {
            if (candidate.isStatic() == staticMethod && candidate.getParameters().isEmpty()) {
                matches.add(candidate);
            }
        }
        return matches;
    }

    public static TypeDeclaration<?> configuredTarget(MethodCallExpr site, Expression scope) {
        VariableDeclarator invoker = LocalTypes.stableLocal(scope).orElse(null);
        Node owner = Nodes.enclosingCallable(site).orElse(null);
        if (invoker == null || owner == null) {
            return null;
        }
        TypeDeclaration<?> selected = null;
        for (MethodCallExpr call : owner.findAll(MethodCallExpr.class)) {
            if (call.getScope().isEmpty() || LocalTypes.aliasRoot(call.getScope().orElseThrow()).orElse(null) != invoker) {
                continue;
            }
            if (call.getNameAsString().equals("setArguments")) {
                return null;
            }
            if (call.getArguments().size() != 1 || !Evidence.named(call, "setTargetObject", "setTargetClass", "setBeanClass")) {
                continue;
            }
            Expression value = call.getArgument(0);
            TypeDeclaration<?> type = call.getNameAsString().equals("setTargetObject")
                    ? ConcreteReceiver.allocatedType(value) : ReflectiveCalls.owner(value);
            if (type == null || selected != null && selected != type) {
                return null;
            }
            selected = type;
        }
        return selected;
    }

    public static TypeDeclaration<?> definition(Expression source, int depth) {
        if (depth <= 0) {
            return null;
        }
        if (source instanceof ObjectCreationExpr object && object.getArguments().size() == 1
                && object.getType().getNameAsString().equals("RootBeanDefinition")
                && LibraryTypes.isType(object.getType(), "org.springframework.beans.factory.support.RootBeanDefinition")) {
            return ReflectiveCalls.owner(object.getArgument(0));
        }
        if (source instanceof MethodCallExpr call) {
            if (Evidence.named(call, "genericBeanDefinition", "rootBeanDefinition")
                    && !call.getArguments().isEmpty() && LibrarySymbols.qualified(call, BUILDER)) {
                return ReflectiveCalls.owner(call.getArgument(0));
            }
            if (call.getScope().isPresent() && Evidence.named(call, "setScope", "setLazyInit", "setInitMethodName",
                    "setDestroyMethodName", "addPropertyValue", "addConstructorArgValue", "getBeanDefinition")) {
                return definition(LocalTypes.initialExpression(call.getScope().orElseThrow()), depth - 1);
            }
        }
        return null;
    }

    public static TypeDeclaration<?> product(MethodDeclaration factory) {
        if (factory.getBody().isEmpty()) {
            return null;
        }
        List<ReturnStmt> results = factory.getBody().orElseThrow().findAll(ReturnStmt.class, statement ->
                Nodes.enclosingCallable(statement).orElse(null) == factory && !Nodes.isInNestedScope(statement, factory));
        if (results.size() != 1 || results.getFirst().getExpression().isEmpty()) {
            return null;
        }
        return ConcreteReceiver.allocatedType(results.getFirst().getExpression().orElseThrow());
    }
}
