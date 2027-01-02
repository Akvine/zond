package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.TypeImports;
import ru.akvine.zond.models.SourceFile;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Возможные источники persistence context. Один вызов remove(), clear() или close() его не создаёт. */
public final class PersistenceOrigins {
    private static final Set<String> MANAGERS = Set.of(
            "jakarta.persistence.EntityManager", "javax.persistence.EntityManager", "org.hibernate.Session");
    private static final Set<String> FACTORIES = Set.of(
            "jakarta.persistence.EntityManagerFactory", "javax.persistence.EntityManagerFactory",
            "org.hibernate.SessionFactory");

    private final Set<MethodDeclaration> providers = Collections.newSetFromMap(new IdentityHashMap<>());

    public PersistenceOrigins(Review scan) {
        // Один файл может содержать общие поля, вложенные типы и несколько реализаций.
        for (SourceFile source : scan.context().sources()) {
            for (ClassOrInterfaceType type : source.nodesOf(ClassOrInterfaceType.class)) {
                if (context(type) || factory(type)) {
                    providers.addAll(source.nodesOf(MethodDeclaration.class));
                    break;
                }
            }
        }
        scan.calls("openSession", "createEntityManager", "getCurrentSession")
                .forEach(this::supply);
    }

    public void supply(MethodCallExpr call) {
        call.findAncestor(MethodDeclaration.class).ifPresent(providers::add);
    }

    public boolean isEmpty() {
        return providers.isEmpty();
    }

    public Set<MethodDeclaration> callers(CallGraph graph) {
        return graph.callersReaching(providers,
                call -> target(graph.targetsOf(call.site()), call.site()) == call.target());
    }

    /** Состояние менеджера передаётся только в тело конкретной синхронной реализации. */
    public static MethodDeclaration target(List<MethodDeclaration> targets, MethodCallExpr call) {
        if (targets.size() != 1) {
            return null;
        }
        MethodDeclaration method = targets.getFirst();
        if (method.getBody().isEmpty() || method.getParameters().size() != call.getArguments().size()
                || TransactionScopes.isAsync(method) && TransactionScopes.throughProxy(call, method)) {
            return null;
        }
        return method;
    }

    public static boolean context(Type type) {
        return type instanceof ClassOrInterfaceType named && contextName(named.getNameAsString())
                && compatible(named, MANAGERS);
    }

    /** Тип уточнён по имени. Объявление с явным импортом может исключить одноимённый класс. */
    public static boolean allowsContext(Expression expression) {
        return LibraryTypes.declared(expression)
                .filter(type -> type instanceof ClassOrInterfaceType named && contextName(named.getNameAsString()))
                .map(PersistenceOrigins::context).orElse(true);
    }

    public static boolean contextName(String type) {
        return type.equals("Session") || type.equals("EntityManager");
    }

    public static boolean factory(Type type) {
        return type instanceof ClassOrInterfaceType named && factoryName(named.getNameAsString())
                && compatible(named, FACTORIES);
    }

    public static boolean factoryName(String type) {
        return type.equals("SessionFactory") || type.equals("EntityManagerFactory");
    }

    public static boolean factory(Expression expression) {
        return LocalTypes.typeOf(expression).filter(PersistenceOrigins::factoryName).isPresent()
                && LibraryTypes.declared(expression)
                .filter(type -> type instanceof ClassOrInterfaceType named && factoryName(named.getNameAsString()))
                .map(PersistenceOrigins::factory).orElse(true);
    }

    private static boolean compatible(ClassOrInterfaceType type, Set<String> known) {
        if (type.getScope().isPresent()) {
            return known.contains(type.getNameWithScope()) || Types.isKindOf(type, known).orElse(false);
        }
        TypeImports imports = type.findCompilationUnit().map(TypeImports::of).orElse(null);
        if (imports != null) {
            String suffix = "." + type.getNameAsString();
            for (String item : imports.explicit()) {
                if (item.endsWith(suffix)) {
                    return known.contains(item) || Types.isKindOf(type, known).orElse(false);
                }
            }
        }
        return true;
    }
}
