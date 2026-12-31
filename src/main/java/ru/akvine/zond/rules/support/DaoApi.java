package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Optional;
import java.util.Set;

/** Точки создания и прямого выполнения запроса, у которых первый аргумент содержит SQL или JPQL. */
public enum DaoApi {
    PREPARED, JPA, TEMPLATE, NAMED_TEMPLATE;

    private static final Set<String> TEMPLATE_METHODS = Set.of(
            "update", "query", "queryForObject", "queryForList", "queryForMap", "queryForRowSet", "queryForStream");
    private static final Set<String> JPA_FACTORIES = Set.of("EntityManager", "Session", "StatelessSession");
    private static final Set<String> JPA_METHODS = Set.of("createQuery", "createNativeQuery", "createSelectionQuery",
            "createMutationQuery", "createNativeMutationQuery", "createSQLQuery");
    private static final Set<String> JPA_EXECUTE = Set.of(
            "getResultList", "getResultStream", "getSingleResult", "getSingleResultOrNull", "executeUpdate",
            "list", "stream", "uniqueResult", "uniqueResultOptional", "scroll");
    private static final Set<String> OPTIONS = Set.of("setMaxResults", "setFirstResult", "setHint", "setLockMode",
            "setFlushMode", "setReadOnly", "setCacheable", "setFetchSize", "setTimeout", "setQueryTimeout",
            "setMaxRows", "setFetchDirection", "setLargeMaxRows", "setEscapeProcessing", "setComment");

    public static boolean accepts(String method) {
        return TEMPLATE_METHODS.contains(method) || JPA_METHODS.contains(method) || "prepareStatement".equals(method);
    }

    public static boolean templateMethod(String method) {
        return TEMPLATE_METHODS.contains(method);
    }

    public static boolean jpaExecution(String method) {
        return JPA_EXECUTE.contains(method);
    }

    public static boolean option(String method) {
        return OPTIONS.contains(method);
    }

    public static boolean jpaBinding(String method) {
        return "setParameter".equals(method) || "setParameterList".equals(method);
    }

    public static boolean namedExecution(MethodCallExpr call) {
        String name = call.getNameAsString();
        return (templateMethod(name) || name.equals("execute"))
                && call.getScope().filter(JdbcBatches::hasSpringContract).filter(JdbcBatches::isNamedTemplate).isPresent();
    }

    public static Optional<DaoApi> of(MethodCallExpr call) {
        String method = call.getNameAsString();
        if (call.getScope().isEmpty() || call.getArguments().isEmpty() || !accepts(method)) {
            return Optional.empty();
        }
        Expression scope = call.getScope().get();
        String type = LocalTypes.typeOf(scope).orElse("");
        if (templateMethod(method)) {
            if (!JdbcBatches.hasSpringContract(scope)) {
                return Optional.empty();
            }
            return Optional.of(JdbcBatches.isNamedTemplate(scope) ? NAMED_TEMPLATE : TEMPLATE);
        }
        if ("prepareStatement".equals(method)) {
            // В лямбде PreparedStatementCreator тип connection может быть не указан.
            boolean statement = call.getParentNode().orElse(null) instanceof VariableDeclarator variable
                    && "PreparedStatement".equals(LocalTypes.typeName(variable.getType()));
            if ("Connection".equals(type)) {
                return JdbcReceivers.connection(scope) ? Optional.of(PREPARED) : Optional.empty();
            }
            return statement ? Optional.of(PREPARED) : Optional.empty();
        }
        if (scope instanceof MethodCallExpr unwrap && hibernateSession(unwrap)) {
            return Optional.of(JPA);
        }
        if (!JPA_FACTORIES.contains(type)) {
            return Optional.empty();
        }
        boolean contract = type.equals("EntityManager")
                ? JdbcReceivers.contract(scope, type, "jakarta.persistence.EntityManager")
                || JdbcReceivers.contract(scope, type, "javax.persistence.EntityManager")
                : JdbcReceivers.contract(scope, type, "org.hibernate." + type);
        return contract ? Optional.of(JPA) : Optional.empty();
    }

    public static boolean hibernateSession(MethodCallExpr unwrap) {
        if (!unwrap.getNameAsString().equals("unwrap") || unwrap.getArguments().size() != 1
                || !unwrap.getArgument(0).isClassExpr() || unwrap.getScope().isEmpty()) {
            return false;
        }
        Expression source = unwrap.getScope().get();
        return LibraryTypes.compatible(unwrap.getArgument(0).asClassExpr().getType(), "org.hibernate.Session")
                && LocalTypes.typeOf(source).filter("EntityManager"::equals).isPresent()
                && (JdbcReceivers.contract(source, "EntityManager", "jakarta.persistence.EntityManager")
                || JdbcReceivers.contract(source, "EntityManager", "javax.persistence.EntityManager"));
    }
}
