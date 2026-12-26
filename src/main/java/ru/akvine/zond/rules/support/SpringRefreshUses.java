package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Отделяет регистрацию плагинов после обновления контекста от поиска зависимостей при обработке запросов. */
public final class SpringRefreshUses {
    private static final String EVENT = "org.springframework.context.event.ContextRefreshedEvent";
    private static final String LISTENER = "org.springframework.context.ApplicationListener";
    private static final Set<String> LOOKUPS = Set.of("getBeansWithAnnotation", "getBeansOfType", "getBeanNamesForType");
    private static final int MAX_DELEGATIONS = 12;
    private final Map<MethodDeclaration, Boolean> registration = new IdentityHashMap<>();
    private final List<SourceFile> files;
    private CallGraph graph;

    public SpringRefreshUses(List<SourceFile> files) {
        this.files = files;
    }

    public boolean registers(MethodCallExpr lookup) {
        if (!LOOKUPS.contains(lookup.getNameAsString()) || lookup.getArguments().isEmpty()
                || !lookup.getArgument(0).isClassExpr()) {
            return false;
        }
        return Nodes.enclosingCallable(lookup).filter(MethodDeclaration.class::isInstance)
                .map(MethodDeclaration.class::cast).filter(method -> onlyOnRefresh(method, 0)).isPresent();
    }

    private boolean onlyOnRefresh(MethodDeclaration method, int depth) {
        Boolean known = registration.get(method);
        if (known != null) {
            return known;
        }
        if (refreshCallback(method)) {
            registration.put(method, true);
            return true;
        }
        if (depth >= MAX_DELEGATIONS || !method.isPrivate() && !method.isStatic()
                || ApplicationEntrypoints.registered(method)) {
            return false;
        }
        // Цикл или вызов из обычного метода не подтверждает одноразовую регистрацию.
        registration.put(method, false);
        if (graph == null) {
            graph = CallGraph.of(files);
        }
        List<CallGraph.Call> callers = graph.callsTo(method);
        if (callers.isEmpty()) {
            return false;
        }
        for (CallGraph.Call caller : callers) {
            if (graph.targetsOf(caller.site()).size() != 1 || !onlyOnRefresh(caller.caller(), depth + 1)) {
                return false;
            }
        }
        registration.put(method, true);
        return true;
    }

    private static boolean refreshCallback(MethodDeclaration method) {
        if (method.getParameters().size() != 1 || !LibraryTypes.isType(method.getParameter(0).getType(), EVENT)) {
            return false;
        }
        if (Annotations.has(method, "EventListener")) {
            return true;
        }
        return method.getNameAsString().equals("onApplicationEvent")
                && method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                && owner.getImplementedTypes().stream().anyMatch(type -> LibraryTypes.isType(type, LISTENER));
    }
}
