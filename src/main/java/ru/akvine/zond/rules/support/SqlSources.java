package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Точки выполнения запросов. Значение константы проверяется в месте её использования. */
public final class SqlSources {
    private static final DataKey<List<Query>> JAVA_QUERIES = new DataKey<>() {};
    private static final Set<String> JDBC = Set.of("query", "queryForList", "queryForObject", "queryForMap",
            "queryForStream", "queryForRowSet", "update", "batchUpdate", "execute", "executeQuery", "executeUpdate",
            "executeLargeUpdate", "addBatch", "sql");
    private static final Set<String> JDBC_TYPES = Set.of("JdbcTemplate", "NamedParameterJdbcTemplate",
            "JdbcOperations", "NamedParameterJdbcOperations", "Statement", "JdbcClient", "DatabaseClient",
            "JdbcAggregateTemplate");
    private static final Set<String> NATIVE = Set.of("NamedNativeQuery", "NativeQuery", "Select", "Update",
            "Insert", "Delete", "SQLDelete", "SQLInsert", "SQLUpdate", "SQLDeleteAll");
    private static final Set<String> QUERY_MEMBERS = Set.of("value", "query", "countQuery", "sql");
    private static final Pattern COMMAND = Pattern.compile("(?is)^\\s*(select|update|delete|insert|with|from)\\b");
    private static final Pattern MAPPER = Pattern.compile(
            "(?is)<(select|insert|update|delete)\\b[^>]*>(.*?)</\\1\\s*>");
    private static final Pattern DYNAMIC = Pattern.compile("(?i)<\\s*/?\\s*[a-z]+\\b|\\$\\{");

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
                collectMapper(file, queries);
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
                    if (JDBC.contains(name) && jdbc(call)) {
                        add(queries, source.path(), call.getArgument(0), true);
                    }
                }
            }
        }
        return queries;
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
        Optional<String> value = QueryTexts.constant(expression);
        if (value.isEmpty() || TestClasses.isInside(expression)) {
            return;
        }
        String text = value.get();
        if (COMMAND.matcher(SqlLexer.mask(text)).find() && !text.contains("${")) {
            int line = expression.getBegin().map(position -> position.line).orElse(1);
            queries.add(new Query(file, line, text, Optional.of(expression), nativeSql));
        }
    }

    public static String withoutXmlComments(String xml) {
        int start = xml.indexOf("<!--");
        if (start < 0) {
            return xml;
        }
        char[] result = xml.toCharArray();
        while (start >= 0) {
            int end = xml.indexOf("-->", start + 4);
            int limit = end < 0 ? xml.length() : end + 3;
            for (int i = start; i < limit; i++) {
                if (!SqlLexer.lineBreak(result[i])) {
                    result[i] = ' ';
                }
            }
            start = xml.indexOf("<!--", limit);
        }
        return new String(result);
    }

    public static void collectMapper(TextFile file, List<Query> target) {
        String xml = withoutXmlComments(String.join("\n", file.lines()));
        Matcher matcher = MAPPER.matcher(xml);
        int line = 1;
        int previous = 0;
        while (matcher.find()) {
            for (int i = previous; i < matcher.start(); i++) {
                if (xml.charAt(i) == '\n') {
                    line++;
                }
            }
            previous = matcher.start();
            String sql = matcher.group(2).replace("<![CDATA[", "").replace("]]>", "");
            if (!DYNAMIC.matcher(sql).find() && !sql.contains("<!--")) {
                target.add(new Query(file.path(), line, sql, Optional.empty(), true));
            }
        }
    }
}
