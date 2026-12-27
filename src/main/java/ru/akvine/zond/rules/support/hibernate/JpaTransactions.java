package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Set;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringContexts;
import ru.akvine.zond.rules.support.SpringDataTypes;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

/** Устанавливает границу транзакции в точке выполнения. Создание запроса и его выполнение могут быть разнесены. */
public final class JpaTransactions {
    private static final Set<String> CRUD_READS = Set.of("findById", "findAll", "findAllById", "existsById",
            "getOne", "getById", "getReferenceById", "count", "findOne", "exists");

    private JpaTransactions() {
    }

    public static void locks(Review scan) {
        scan.methods().filter(method -> !method.getAnnotations().isEmpty()
                        && JpaLocks.mode(method).filter(JpaLocks::active).isPresent())
                .forEach(method -> repository(scan, method));
        scan.calls("find", "lock", "refresh").filter(call -> !call.getArguments().isEmpty()).forEach(call -> {
            String name = call.getNameAsString();
            if (name.equals("find") && call.getArguments().size() < 3) {
                return;
            }
            String mode = JpaLocks.mode(call).orElse("");
            if (mode.isEmpty() || name.equals("find") && !JpaLocks.active(mode) || OrmCalls.session(call) == null) {
                return;
            }
            if (mode.equals("NONE") && name.equals("refresh") && !sharedContext(call)) {
                return;
            }
            require(scan, call, name + " с режимом " + mode, false);
        });
        scan.calls("setLockMode").filter(option -> JpaLocks.mode(option).filter(JpaLocks::active).isPresent())
                .filter(option -> QuerySession.factory(option).map(OrmCalls::session).isPresent())
                .forEach(option -> QuerySession.executions(option).forEach(read ->
                        require(scan, read, "исполнения запроса с " + JpaLocks.mode(option).orElseThrow(), false)));
    }

    private static void repository(Review scan, MethodDeclaration method) {
        if (method.getBody().isPresent() || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type)
                || !type.isInterface() || RepositoryEntities.entityOf(type, scan.classes()).isEmpty()) {
            return;
        }
        AnnotationExpr tx = TransactionalAnnotations.findEffective(method).orElse(null);
        if (tx == null && CRUD_READS.contains(method.getNameAsString()) && Queries.find(method).isEmpty()) {
            return;
        }
        boolean suspended = tx != null && TransactionalAnnotations.excludesTransaction(tx);
        if (tx != null && !suspended && !TransactionalAnnotations.supportsOnly(tx)) {
            return;
        }
        for (CallGraph.Call call : scan.graph().callsTo(method)) {
            if (call.site().getScope().filter(SpringDataTypes::receiver).isPresent()
                    && scan.graph().declarationOf(call.site()).orElse(null) == method) {
                require(scan, call.site(), "вызова " + method.getNameAsString() + " с @Lock", suspended);
            }
        }
    }

    public static void writes(Review scan) {
        scan.calls("persist", "merge", "remove", "flush", "executeUpdate").forEach(call -> {
            String method = call.getNameAsString();
            if (method.equals("executeUpdate")) {
                MethodCallExpr factory = QuerySession.factory(call).orElse(null);
                if (factory == null || !call.getArguments().isEmpty() || OrmCalls.session(factory) == null) {
                    return;
                }
            } else {
                if (call.getArguments().size() != (method.equals("flush") ? 0 : 1)
                        || OrmCalls.session(call) == null || !method.equals("flush") && !sharedContext(call)) {
                    return;
                }
            }
            require(scan, call, "вызова " + method + " в JPA", false);
        });
    }

    /** Расширенный контекст допускает накопление изменений до присоединения к транзакции. */
    private static boolean sharedContext(MethodCallExpr call) {
        Node source = OrmCalls.session(call);
        if (source == null || LocalTypes.declaredType(source).filter("EntityManager"::equals).isEmpty()) {
            return false;
        }
        if (source.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            AnnotationExpr annotation = HibernateMappings.jpa(field, "PersistenceContext").orElse(null);
            if (annotation != null) {
                return Queries.member(annotation, "type").filter(value -> value.toString().endsWith("EXTENDED")).isEmpty();
            }
        }
        return source instanceof Parameter
                || source.getParentNode().orElse(null) instanceof FieldDeclaration;
    }

    /** Внешний владелец Session часто передаёт её в callback с уже открытой транзакцией. */
    public static boolean externalSession(MethodCallExpr operation, MethodDeclaration method, CallGraph graph) {
        MethodCallExpr call = operation.getNameAsString().equals("executeUpdate")
                ? QuerySession.factory(operation).orElse(operation) : operation;
        if (!(OrmCalls.session(call) instanceof Parameter session)
                || !LibraryTypes.isType(session.getType(), "org.hibernate.Session")) {
            return false;
        }
        return !method.isPrivate() && graph.callsTo(method).isEmpty()
                && graph.contexts().of(method).boundaries().isEmpty()
                && TransactionalAnnotations.findEffective(method).isEmpty();
    }

    private static void require(Review scan, MethodCallExpr call, String operation, boolean suspended) {
        MethodDeclaration owner = call.findAncestor(MethodDeclaration.class).orElse(null);
        if (owner == null || TestClasses.isInside(call) || ConstantValues.isUnreachable(call, owner)) {
            return;
        }
        CallGraph graph = scan.graph();
        if (!suspended && (TransactionScopes.isInTransaction(call, graph) || externalSession(call, owner, graph))) {
            return;
        }
        SpringContexts.Scope scope = graph.contexts().of(owner).at(call);
        if (!suspended && (scope == SpringContexts.Scope.POSSIBLE_CALLBACK || scope == SpringContexts.Scope.POSSIBLE_MANUAL)) {
            return;
        }
        String advice = suspended ? "Настройка propagation запрещает активную транзакцию."
                : "Проверьте @Transactional на сервисе или откройте транзакцию до этой операции.";
        scan.report(call, "Для " + operation + " не установлена активная транзакция."
                + " В транзакционном контексте JPA возможен TransactionRequiredException. " + advice);
    }
}
