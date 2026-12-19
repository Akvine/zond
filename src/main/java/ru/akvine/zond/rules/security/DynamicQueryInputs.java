package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import ru.akvine.zond.rules.support.DaoApi;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.QueryFragments;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.SqlLexer;

/** Отмечаем неизвестные части текста до форматирования и проверяем только те, которые попали в запрос. */
public final class DynamicQueryInputs {
    private static final Set<String> INTEGRAL = Set.of(
            "byte", "short", "int", "long", "Byte", "Short", "Integer", "Long", "BigInteger");
    private static final Set<String> EXECUTE = Set.of(
            "execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "addBatch");
    private static final Set<String> COMPOSITE = Set.of("format", "formatted", "append", "toString", "concat", "join");
    private static final Pattern MARKER = Pattern.compile("\001([0-9]{1,3})\002");
    private static final Pattern SQL = Pattern.compile(
            "(?is)^\\s*(?:select|from|with|update|delete|insert|merge|call)\\b|^\\s*\\{\\s*(?:\\?\\s*=\\s*)?call\\b");
    private final List<Expression> parts = new ArrayList<>();

    public static boolean accepts(MethodCallExpr call) {
        if (call.getArguments().isEmpty() || call.getScope().isEmpty() || call.getArgument(0).isLiteralExpr()) {
            return false;
        }
        String method = call.getNameAsString();
        if (DaoApi.accepts(method)) {
            return DaoApi.of(call).isPresent();
        }
        if (!EXECUTE.contains(method) && !"sql".equals(method) && !"prepareCall".equals(method)) {
            return false;
        }
        String type = LocalTypes.typeOf(call.getScope().get()).orElse("");
        return switch (method) {
            case "sql" -> "JdbcClient".equals(type) || "DatabaseClient".equals(type);
            case "prepareCall" -> "Connection".equals(type);
            default -> "Statement".equals(type) || "JdbcTemplate".equals(type) || "JdbcOperations".equals(type);
        };
    }

    public List<Expression> usedIn(Expression expression) {
        List<String> alternatives = new QueryVariants(this::mark).atUse(expression);
        if (parts.isEmpty()) {
            return List.of();
        }
        boolean[] used = new boolean[parts.size()];
        List<Expression> result = new ArrayList<>();
        for (String text : alternatives) {
            if (!SQL.matcher(SqlLexer.mask(text)).find()) {
                continue;
            }
            Matcher marker = MARKER.matcher(text);
            while (marker.find()) {
                int index = Integer.parseInt(marker.group(1));
                if (index < parts.size() && !used[index]) {
                    used[index] = true;
                    result.add(parts.get(index));
                }
            }
        }
        return result;
    }

    public QueryFragments mark(Expression expression) {
        // При неизвестном шаблоне нельзя считать, что все его аргументы обязательно использованы.
        if (parts.size() >= 64
                || expression instanceof MethodCallExpr call && COMPOSITE.contains(call.getNameAsString())
                || !(expression.isNameExpr() || expression.isFieldAccessExpr() || expression.isMethodCallExpr())) {
            return QueryFragments.UNKNOWN;
        }
        if (LocalTypes.typeOf(expression).filter(INTEGRAL::contains).isPresent()) {
            return QueryFragments.text("0");
        }
        String marker = "\001" + parts.size() + "\002";
        parts.add(expression);
        return QueryFragments.text(marker);
    }
}
