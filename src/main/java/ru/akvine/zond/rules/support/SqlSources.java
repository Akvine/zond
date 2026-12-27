package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.TextFile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Точки выполнения запросов. Значение константы проверяется в месте её использования. */
public final class SqlSources {
    private static final DataKey<List<Query>> JAVA_QUERIES = new DataKey<>() {};
    private static final Set<String> MANAGERS = Set.of("DataManager", "UnconstrainedDataManager");
    private static final Set<String> JDBC = Set.of("query", "queryForList", "queryForObject", "queryForMap",
            "queryForStream", "queryForRowSet", "update", "batchUpdate", "execute", "executeQuery", "executeUpdate",
            "executeLargeUpdate", "addBatch", "sql");
    private static final Set<String> JDBC_TYPES = Set.of("JdbcTemplate", "NamedParameterJdbcTemplate",
            "JdbcOperations", "NamedParameterJdbcOperations", "Statement", "JdbcClient", "DatabaseClient",
            "JdbcAggregateTemplate");
    private static final Set<String> NATIVE = Set.of("NamedNativeQuery", "NativeQuery", "Select", "Update",
            "Insert", "Delete", "SQLDelete", "SQLInsert", "SQLUpdate", "SQLDeleteAll");
    private static final Set<String> QUERY_MEMBERS = Set.of("value", "query", "countQuery", "sql");
    private static final Pattern COMMAND = Pattern.compile("(?is)^\\s*(?:\\(\\s*)*+(select|update|delete|insert|with|from)\\b");

    private SqlSources() {
    }

    public record Query(Path file, int line, String text, Optional<Node> node, boolean nativeSql) {
    }

    public record Index(List<Query> queries) {
    }

    public static List<Query> of(ScanContext context) {
        return context.indexes().module(Index.class, () -> new Index(collect(context))).queries();
    }

    public static List<Query> collect(ScanContext context) {
        List<Query> queries = new ArrayList<>();
        for (SourceFile source : context.sources()) {
            if (!TestPaths.isTest(source.path())) {
                queries.addAll(javaQueries(source));
            }
        }
        for (TextFile file : context.textFiles()) {
            if (file.type() == TextFileType.MYBATIS_MAPPER && !TestPaths.isTest(file.path())) {
                MyBatisQueries.collect(file, queries);
            }
        }
        return List.copyOf(queries);
    }

    public static List<Query> javaQueries(SourceFile source) {
        synchronized (source.unit()) {
            if (source.unit().containsData(JAVA_QUERIES)) {
                return source.unit().getData(JAVA_QUERIES);
            }
        }
        // Поиск констант сам обращается к индексам AST. Не держим монитор во время разрешения имён.
        List<Query> found = List.copyOf(findQueries(source));
        synchronized (source.unit()) {
            source.unit().setData(JAVA_QUERIES, found);
        }
        return found;
    }

    public static List<Query> findQueries(SourceFile source) {
        List<Query> queries = new ArrayList<>();
        for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
            String name = annotation.getName().getIdentifier();
            boolean nativeSql = NATIVE.contains(name) || "Query".equals(name) && Queries.isNative(annotation);
            if (!nativeSql && !"Query".equals(name) && !"NamedQuery".equals(name)) {
                continue;
            }
            if (QueryDialects.nonRelational(annotation)) {
                continue;
            }
            if (annotation.isSingleMemberAnnotationExpr()) {
                add(queries, source.path(), annotation.asSingleMemberAnnotationExpr().getMemberValue(), nativeSql);
            } else if (annotation.isNormalAnnotationExpr()) {
                for (MemberValuePair pair : annotation.asNormalAnnotationExpr().getPairs()) {
                    if (QUERY_MEMBERS.contains(pair.getNameAsString())) {
                        add(queries, source.path(), pair.getValue(), nativeSql);
                    }
                }
            }
        }
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (call.getArguments().isEmpty()) {
                continue;
            }
            String name = call.getNameAsString();
            if (jmixQuery(call)) {
                add(queries, source.path(), call.getArgument(0), false);
                continue;
            }
            if (DaoApi.accepts(name) && !DaoApi.templateMethod(name) && call.getScope().isPresent()) {
                String type = Evidence.receiverType(call);
                if (!type.isEmpty() && DaoApi.of(call).isEmpty()
                        && !type.equals("SharedSessionContract")) {
                    continue;
                }
            }
            switch (name) {
                case "createQuery", "createSelectionQuery", "createMutationQuery" ->
                        add(queries, source.path(), call.getArgument(0), false);
                case "createNativeQuery", "createNativeMutationQuery", "createSQLQuery", "prepareStatement" ->
                        add(queries, source.path(), call.getArgument(0), true);
                default -> {
                    if (JDBC.contains(name) && jdbc(call) && !JdbcBatchRows.empty(call)) {
                        add(queries, source.path(), call.getArgument(0), true);
                    }
                }
            }
        }
        return queries;
    }

    public static boolean jmixQuery(MethodCallExpr call) {
        if (call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return false;
        }
        String method = call.getNameAsString();
        if (method.equals("loadValue") || method.equals("loadValues")) {
            return MANAGERS.contains(Evidence.receiverType(call));
        }
        return method.equals("query") && call.getScope().get() instanceof MethodCallExpr load
                && load.getNameAsString().equals("load") && MANAGERS.contains(Evidence.receiverType(load));
    }

    public static boolean jdbc(MethodCallExpr call) {
        String type = Evidence.receiverType(call);
        if (!type.isEmpty()) {
            return JDBC_TYPES.contains(type) || type.endsWith("JdbcTemplate");
        }
        return switch (Evidence.receiver(call)) {
            case "jdbc", "jdbcTemplate", "namedJdbcTemplate", "namedParameterJdbcTemplate", "jdbcOperations",
                    "stmt", "statement", "jdbcClient", "databaseClient" -> true;
            default -> call.getScope().filter(Expression::isMethodCallExpr)
                    .map(scope -> "createStatement".equals(scope.asMethodCallExpr().getNameAsString())).orElse(false);
        };
    }

    public static void add(List<Query> queries, Path file, Expression expression, boolean nativeSql) {
        if (TestClasses.isInside(expression)) {
            return;
        }
        for (String text : QueryVariants.resolve(expression)) {
            if (COMMAND.matcher(SqlLexer.mask(text)).find() && !text.contains("${")) {
                int line = expression.getBegin().map(position -> position.line).orElse(1);
                queries.add(new Query(file, line, text, Optional.of(expression), nativeSql));
            }
        }
    }

    /** Инициализатор локальной переменной может быть только началом команды. Проверим результат в DAO. */
    public static boolean usedFragment(Node node) {
        VariableDeclarator variable = node.findAncestor(VariableDeclarator.class).orElse(null);
        if (variable == null) {
            return false;
        }
        return Nodes.enclosingCallable(variable).flatMap(scope -> scope.findFirst(NameExpr.class,
                name -> name.getNameAsString().equals(variable.getNameAsString())
                        && LocalTypes.findDeclaration(name).orElse(null) == variable)).isPresent();
    }
}
