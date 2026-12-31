package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.files.IndexFilter;
import ru.akvine.zond.rules.support.JdbcLikePatterns;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.QuerySpan;

import java.util.Optional;
import java.util.Set;

/** Значение начального символа шаблона, включая составные выражения и параметры JDBC. */
public record LikePrefix(boolean wildcard, boolean fixed, Expression binding) {
    private static final Set<String> WRAPPERS = Set.of("lower", "upper", "concat");
    public static final LikePrefix UNKNOWN = new LikePrefix(false, false, null);
    public static final LikePrefix PREFIX = new LikePrefix(false, true, null);
    public static final LikePrefix WILDCARD = new LikePrefix(true, false, null);

    public static LikePrefix of(QueryTexts.QueryText query, SqlTokens sql, int operator, QuerySpan right) {
        int position = right.start();
        int escape = right.find(sql, "escape");
        if (escape >= 0) {
            String literal = IndexFilter.literal(sql, query.text(), escape + 1);
            if (literal.isEmpty() || literal.equals("'%'") || literal.equals("'_'")) {
                return UNKNOWN;
            }
        }
        while (position < right.end()) {
            if (WRAPPERS.contains(sql.symbol(position)) && sql.is(position + 1, "(")) {
                position += 2;
            } else if (sql.is(position, "(")) {
                position++;
            } else if ((sql.is(position, "n") || sql.is(position, "e")) && sql.is(position + 1, "?")) {
                position++;
            } else {
                break;
            }
        }
        if (position >= right.end()) {
            return UNKNOWN;
        }
        String token = sql.symbol(position);
        if (token.equals("%") && (sql.symbol(position + 1).startsWith(":")
                || sql.symbol(position + 1).startsWith("?"))) {
            return WILDCARD;
        }
        int start = sql.tokens().get(position).start();
        if (token.equals("?") && query.text().charAt(start) == '\'' && start + 1 < query.text().length()) {
            char first = query.text().charAt(start + 1);
            if (first == '%' || first == '_') {
                return WILDCARD;
            }
            return first == '\'' ? UNKNOWN : PREFIX;
        }
        if (query.node().isPresent() && (token.startsWith(":") || token.startsWith("?"))) {
            String masked = SqlLexer.mask(query.text());
            Optional<Expression> bound = JdbcLikePatterns.leading(query.node().get(), masked, start);
            if (bound.isPresent()) {
                return new LikePrefix(true, false, bound.get());
            }
        }
        return UNKNOWN;
    }
}
