package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Set;

/** Точки выполнения команд. Создание запроса и настройка параметров сами запрос не выполняют. */
public final class DatabaseExecution {
    private static final Set<String> TEMPLATE = Set.of("JdbcTemplate", "JdbcOperations",
            "NamedParameterJdbcTemplate", "NamedParameterJdbcOperations");
    private static final Set<String> STATEMENTS = Set.of("Statement", "PreparedStatement", "CallableStatement");
    private static final Set<String> EXECUTE = Set.of("execute", "executeQuery", "executeUpdate",
            "executeLargeUpdate", "executeBatch", "executeLargeBatch");
    private static final Set<String> SESSIONS = Set.of("Session", "StatelessSession", "EntityManager");
    private static final Set<String> ENTITY = Set.of("find", "flush", "persist", "merge", "remove", "refresh", "lock");
    private static final Set<String> MANAGED_CHANGES = Set.of("merge", "persist", "remove", "save", "update",
            "delete", "saveOrUpdate");
    private static final Set<String> HIBERNATE = Set.of("save", "delete", "insert", "update", "saveOrUpdate");
    private static final Set<String> MYBATIS = Set.of("selectOne", "selectList", "selectMap",
            "selectCursor", "insert", "update", "delete", "flushStatements");
    private static final Set<String> JPA_QUERY = Set.of(
            "Query", "TypedQuery", "NativeQuery", "SelectionQuery", "MutationQuery", "StoredProcedureQuery");
    private static final Set<String> JPA_FACTORY = Set.of("createQuery", "createNativeQuery", "createSelectionQuery",
            "createMutationQuery", "createNamedQuery", "createNativeMutationQuery", "createSQLQuery",
            "createStoredProcedureQuery", "createNamedStoredProcedureQuery");
    private static final Set<String> JDBC_CLIENT_OPTIONS = Set.of(
            "param", "params", "paramSource", "withKeyColumns", "withGeneratedKeys");
    private static final Set<String> JDBC_CLIENT_TERMINALS = Set.of(
            "single", "optional", "list", "stream", "rowSet", "listOfRows", "singleRow", "singleColumn", "singleValue");
    private static final int MAX_CHAIN = 20;

    private DatabaseExecution() {
    }

    public static boolean executes(MethodCallExpr call) {
        String method = call.getNameAsString();
        if (call.getScope().isEmpty() || !candidate(method)) {
            return false;
        }
        Expression scope = Nodes.unwrap(call.getScope().orElseThrow());
        if (scope instanceof MethodCallExpr chain && terminal(chain, method)) {
            return true;
        }
        String type = LocalTypes.typeOf(scope).orElse("");
        if (TEMPLATE.contains(type)) {
            return DaoApi.templateMethod(method) || method.equals("execute") || method.equals("batchUpdate");
        }
        if (STATEMENTS.contains(type)) {
            return EXECUTE.contains(method);
        }
        if (JPA_QUERY.contains(type)) {
            return DaoApi.jpaExecution(method) || type.equals("StoredProcedureQuery") && method.equals("execute");
        }
        if (SESSIONS.contains(type)) {
            return ENTITY.contains(method) || !type.equals("EntityManager") && HIBERNATE.contains(method);
        }
        return type.equals("SqlSession") && MYBATIS.contains(method);
    }

    /** Изменение состояния объекта может лишь попасть в очередь до flush. */
    public static boolean managedChange(MethodCallExpr call) {
        return MANAGED_CHANGES.contains(call.getNameAsString())
                && call.getScope().flatMap(LocalTypes::typeOf).filter(SESSIONS::contains).isPresent();
    }

    private static boolean candidate(String method) {
        return DaoApi.templateMethod(method) || DaoApi.jpaExecution(method) || method.equals("batchUpdate")
                || EXECUTE.contains(method) || ENTITY.contains(method) || HIBERNATE.contains(method)
                || MYBATIS.contains(method) || JDBC_CLIENT_TERMINALS.contains(method);
    }

    private static boolean terminal(MethodCallExpr chain, String method) {
        if (EXECUTE.contains(method) && ("prepareStatement".equals(chain.getNameAsString())
                || "prepareCall".equals(chain.getNameAsString()) || "createStatement".equals(chain.getNameAsString()))) {
            return receiverIs(chain, "Connection");
        }
        if ((DaoApi.jpaExecution(method) || method.equals("execute")) && jpaQuery(chain, method)) {
            return true;
        }
        return (method.equals("update") || JDBC_CLIENT_TERMINALS.contains(method)) && jdbcClient(chain, method);
    }

    private static boolean jpaQuery(MethodCallExpr chain, String terminal) {
        Expression current = chain;
        for (int i = 0; i < MAX_CHAIN && current instanceof MethodCallExpr step; i++) {
            String method = step.getNameAsString();
            if (JPA_FACTORY.contains(method)) {
                return (!terminal.equals("execute") || method.contains("StoredProcedure"))
                        && step.getScope().flatMap(LocalTypes::typeOf).filter(SESSIONS::contains).isPresent();
            }
            if (!DaoApi.option(method) && !DaoApi.jpaBinding(method)) {
                return false;
            }
            current = step.getScope().map(Nodes::unwrap).orElse(null);
            if (current != null && !current.isMethodCallExpr()) {
                return LocalTypes.typeOf(current).filter(JPA_QUERY::contains)
                        .filter(type -> !terminal.equals("execute") || type.equals("StoredProcedureQuery")).isPresent();
            }
        }
        return false;
    }

    private static boolean jdbcClient(MethodCallExpr chain, String terminal) {
        Expression current = chain;
        if (!terminal.equals("update")) {
            if (!chain.getNameAsString().equals("query")) {
                return false;
            }
            current = chain.getScope().map(Nodes::unwrap).orElse(null);
        }
        for (int i = 0; i < MAX_CHAIN && current instanceof MethodCallExpr step; i++) {
            if (step.getNameAsString().equals("sql")) {
                return receiverIs(step, "JdbcClient");
            }
            if (!JDBC_CLIENT_OPTIONS.contains(step.getNameAsString())) {
                return false;
            }
            current = step.getScope().map(Nodes::unwrap).orElse(null);
        }
        return false;
    }

    private static boolean receiverIs(MethodCallExpr call, String expected) {
        return call.getScope().flatMap(LocalTypes::typeOf).filter(expected::equals).isPresent();
    }
}
