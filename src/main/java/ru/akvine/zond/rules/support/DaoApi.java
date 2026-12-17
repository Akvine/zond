package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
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

    public static Optional<DaoApi> of(MethodCallExpr call) {
        String method = call.getNameAsString();
        if (call.getScope().isEmpty() || call.getArguments().isEmpty() || !accepts(method)) {
            return Optional.empty();
        }
        String type = LocalTypes.typeOf(call.getScope().get()).orElse("");
        if (templateMethod(method)) {
            return switch (type) {
                case "JdbcTemplate", "JdbcOperations" -> Optional.of(TEMPLATE);
                case "NamedParameterJdbcTemplate", "NamedParameterJdbcOperations" -> Optional.of(NAMED_TEMPLATE);
                default -> Optional.empty();
            };
        }
        if ("prepareStatement".equals(method)) {
            // В лямбде PreparedStatementCreator тип connection может быть не указан.
            boolean statement = call.getParentNode().orElse(null) instanceof VariableDeclarator variable
                    && "PreparedStatement".equals(LocalTypes.typeName(variable.getType()));
            return statement || "Connection".equals(type) ? Optional.of(PREPARED) : Optional.empty();
        }
        return JPA_FACTORIES.contains(type) ? Optional.of(JPA) : Optional.empty();
    }
}
