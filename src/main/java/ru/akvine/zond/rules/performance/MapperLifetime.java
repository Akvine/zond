package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.BeanScopes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CallbackLoops;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MapperFactories;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SpringBeans;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Различает работу на элемент данных, на вызов метода, на создание бина и на запуск приложения. */
public final class MapperLifetime {
    private static final Set<String> INITIALIZERS = Set.of("PostConstruct", "PreDestroy");
    private static final Set<String> TASKS = Set.of("submit", "schedule", "scheduleAtFixedRate", "scheduleWithFixedDelay",
            "runAsync", "supplyAsync", "thenApply", "thenAccept", "thenCompose", "thenApplyAsync", "thenAcceptAsync");
    private final List<SourceFile> files;
    private final int targetJava;
    private RepeatedExecutions repeated;
    private MapperInitializers initializers;
    private MapperBeans beans;
    private FactoryCache cache;

    public enum Frequency {
        ELEMENT, METHOD, TASK, SCOPED
    }

    public record Use(Frequency frequency, Node origin, boolean exact) {
    }

    public MapperLifetime(List<SourceFile> files, int targetJava) {
        this.files = files;
        this.targetJava = targetJava;
    }

    public RepeatedExecutions executions() {
        if (repeated == null) {
            repeated = new RepeatedExecutions(CallGraph.of(files), targetJava);
            initializers = new MapperInitializers(files, repeated);
        }
        return repeated;
    }

    public Use usage(Expression site) {
        if (!RepeatedExecutions.active(site)) {
            return null;
        }
        RepeatedExecutions calls = executions();
        if (cache == null) {
            cache = new FactoryCache(CallGraph.of(files), calls, initializers);
        }
        if (cache.retained(site)) {
            return null;
        }
        if (calls.repeated(site)) {
            return new Use(Frequency.ELEMENT, site, true);
        }
        Expression function = CallbackLoops.enclosingFunction(site);
        if (function != null) {
            Node parent = function.getParentNode().orElse(null);
            if (parent instanceof MethodCallExpr call && (TASKS.contains(call.getNameAsString())
                    || CodeContexts.isExecutorCall(call))) {
                return new Use(Frequency.TASK, call, false);
            }
            return null;
        }
        Node scope = Nodes.invocationOwner(site).orElse(null);
        if (scope == null || !(scope.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
            return null;
        }
        if (scope instanceof MethodDeclaration method) {
            Use use = methodUse(method, owner);
            return use != null && use.frequency() == Frequency.METHOD && MapperProduct.returnedByBuilder(method, site)
                    ? null : use;
        }
        Use use = initializers.instanceUse(scope, owner);
        if (use == null && BeanScopes.isShortLived(owner) && scope instanceof ConstructorDeclaration) {
            return new Use(Frequency.SCOPED, owner.getName(), false);
        }
        return use;
    }

    public Use methodUse(MethodDeclaration method, TypeDeclaration<?> owner) {
        boolean bean = Annotations.has(method, "Bean");
        boolean scoped = bean ? BeanScopes.isShortLived(method) : BeanScopes.isShortLived(owner);
        if (bean && !method.isStatic() && !scoped && proxied(owner)) {
            return null;
        }
        Optional<RepeatedExecutions.Origin> origin = executions().origin(method);
        if (origin.isPresent()) {
            return repeated(origin.get());
        }
        CallGraph graph = CallGraph.of(files);
        if (graph.hasInitializerCall(method)) {
            Use use = fromInitializer(method);
            if (use != null || graph.callsTo(method).isEmpty()) {
                return use;
            }
        }
        boolean lifecycle = owner instanceof ClassOrInterfaceDeclaration type && SpringBeans.isBean(type)
                && Annotations.hasAny(method, INITIALIZERS) && CallGraph.incoming(files).uniqueCallsTo(method).isEmpty();
        if (bean) {
            boolean prototype = BeanScopes.isPrototype(method);
            if (prototype || !scoped) {
                if (beans == null) {
                    beans = new MapperBeans(files, executions());
                }
                return beans.repeated(method, owner, prototype);
            }
        }
        if (bean || lifecycle) {
            return scoped ? new Use(Frequency.SCOPED, method.getName(), false) : null;
        }
        if (CodeContexts.isStartupMethod(method) && !Annotations.hasAny(method, INITIALIZERS)) {
            return null;
        }
        if (method.isStatic() && (method.getParameters().isEmpty()
                || MapperFactories.supported(LocalTypes.typeName(method.getType())))) {
            return null;
        }
        return new Use(Frequency.METHOD, method.getName(), true);
    }

    public static boolean proxied(TypeDeclaration<?> owner) {
        return Annotations.find(owner, "Configuration").filter(annotation ->
                AnnotationValues.expressions(annotation, Set.of("proxyBeanMethods")).stream()
                        .noneMatch(value -> value.isBooleanLiteralExpr() && !value.asBooleanLiteralExpr().getValue()))
                .isPresent();
    }

    public static Use repeated(RepeatedExecutions.Origin origin) {
        return new Use(Frequency.ELEMENT, origin.site(), origin.exact());
    }

    public Use fromInitializer(MethodDeclaration method) {
        for (CallGraph.Invocation invocation : CallGraph.invocations(files).uniqueCallsTo(method)) {
            if (!(invocation instanceof CallGraph.Initialization initializer)
                    || !(initializer.caller().getParentNode().orElse(null) instanceof TypeDeclaration<?> type)) {
                continue;
            }
            Use use = initializers.instanceUse(initializer.caller(), type);
            if (use != null) {
                return use;
            }
        }
        return null;
    }
}
