package ru.akvine.zond.rules.files;

import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.PredicatePaths;
import ru.akvine.zond.rules.support.sql.QuerySpan;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Применимость первой позиции индекса к обычному сравнению с колонкой.
 * Ограничение относится к конкретному индексу и исчезает вместе с ним при DROP. */
public record IndexFilter(boolean plain, List<Fact> required) {
    public static final IndexFilter ALL = new IndexFilter(true, List.of());
    public static final IndexFilter EXPRESSION = new IndexFilter(false, List.of());
    public static final String NON_NULL = "not null";
    public static final String IS_NULL = "null";

    public record Fact(String column, String predicate) {
        public Fact renamed(String before, String after) {
            return column.equals(before) ? new Fact(after, predicate) : this;
        }
    }

    public IndexFilter {
        required = List.copyOf(required);
    }

    public boolean covers(Set<Fact> facts) {
        return plain && facts.containsAll(required);
    }

    public IndexFilter renamed(String before, String after) {
        if (required.isEmpty() || required.stream().noneMatch(fact -> fact.column().equals(before))) {
            return this;
        }
        return new IndexFilter(plain, required.stream().map(fact -> fact.renamed(before, after)).toList());
    }

    public static IndexFilter parse(String text) {
        SqlTokens sql = SqlTokens.parse(text);
        int on = sql.find(0, 0, "on");
        int open = sql.find(on + 1, 0, "(");
        if (on < 0 || open < 0) {
            return ALL;
        }
        int first = open + 1;
        while (sql.is(first, "(")) {
            first++;
        }
        if (!sql.identifier(first) || sql.is(first + 1, "(") || sql.is(first + 1, "::")
                || sql.is(first + 1, "+") || sql.is(first + 1, "-") || sql.is(first + 1, "*")
                || sql.is(first + 1, "/") || sql.is(first + 1, "|")) {
            return EXPRESSION;
        }
        IndexFilter result = condition(text, sql, open);
        return result == null ? ALL : result;
    }

    /** null означает, что покрытие по предикату частичного индекса доказать нельзя. */
    public static IndexFilter condition(String text, SqlTokens sql, int open) {
        int where = sql.find(open + 1, 0, "where");
        if (where < 0) {
            return ALL;
        }
        int end = sql.is(sql.size() - 1, ";") ? sql.size() - 1 : sql.size();
        List<List<QuerySpan>> paths = new PredicatePaths(sql).alternatives(new QuerySpan(where + 1, end));
        if (paths.size() != 1) {
            return null;
        }
        List<Fact> required = new ArrayList<>();
        for (QuerySpan term : paths.getFirst()) {
            Fact fact = requirement(sql, text, term);
            if (fact == null) {
                return null;
            }
            required.add(fact);
        }
        return new IndexFilter(true, required);
    }

    public static Fact requirement(SqlTokens sql, String text, QuerySpan term) {
        int start = term.start();
        if (term.size() == 2 && sql.is(start, "not") && sql.identifier(start + 1)) {
            return new Fact(sql.name(start + 1), "false");
        }
        if (!sql.identifier(start)) {
            return null;
        }
        String column = sql.name(start);
        if (term.size() == 1) {
            return new Fact(column, "true");
        }
        if (term.size() == 4 && sql.is(start + 1, "is") && sql.is(start + 2, "not") && sql.is(start + 3, "null")) {
            return new Fact(column, NON_NULL);
        }
        if (term.size() == 3 && sql.is(start + 1, "is") && sql.is(start + 2, "null")) {
            return new Fact(column, IS_NULL);
        }
        if (term.size() == 3 && (sql.is(start + 1, "is") || sql.is(start + 1, "="))) {
            String literal = literal(sql, text, start + 2);
            if (!literal.isEmpty()) {
                return new Fact(column, literal);
            }
        }
        return null;
    }

    /** Строки сравниваются как литералы с сохранением регистра. Значения не попадают в сообщения. */
    public static String literal(SqlTokens sql, String text, int index) {
        String token = sql.symbol(index);
        if (token.isEmpty()) {
            return "";
        }
        if (token.equals("true") || token.equals("false") || Character.isDigit(token.charAt(0))) {
            return token;
        }
        int start = sql.tokens().get(index).start();
        if (token.equals("?") && text.charAt(start) == '\'') {
            int end = SqlLexer.quotedEnd(text, start, '\'');
            if (end > start && end - start <= 256) {
                return text.substring(start, end);
            }
        }
        return "";
    }
}
