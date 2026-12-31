package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.regex.Pattern;

/** ORDER BY оконной функции, CTE или вложенного SELECT не упорядочивает результат внешнего запроса. */
public final class SqlPageOrder {
    private static final Pattern DERIVED = Pattern.compile("OrderBy[A-Z].*");

    private SqlPageOrder() {
    }

    public static boolean sorted(MethodCallExpr query, MethodDeclaration method) {
        AnnotationExpr explicit = method == null ? null : Queries.find(method).orElse(null);
        if (explicit != null) {
            // Явный @Query заменяет построение запроса по имени метода.
            return Queries.text(explicit).map(text -> ordered(SqlTokens.parse(text))).orElse(false);
        }
        return DERIVED.matcher(query.getNameAsString()).find();
    }

    public static boolean ordered(SqlTokens sql) {
        for (int i = 0; i < sql.size(); i++) {
            if (sql.depth(i) == 0 && sql.is(i, "order") && sql.is(i + 1, "by")) {
                return true;
            }
        }
        return false;
    }

    public static boolean offset(String token) {
        if (token.startsWith("?") || token.startsWith(":") || token.startsWith("#{")
                || token.startsWith("$") && token.length() > 1 && Character.isDigit(token.charAt(1))) {
            return true;
        }
        return !token.isEmpty() && token.chars().allMatch(Character::isDigit)
                && token.chars().anyMatch(c -> c != '0');
    }
}
