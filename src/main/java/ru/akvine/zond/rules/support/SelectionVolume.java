package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;

import java.util.List;
import java.util.Set;

import static ru.akvine.zond.rules.support.QueryWindow.ALL;
import static ru.akvine.zond.rules.support.QueryWindow.MATCHING;
import static ru.akvine.zond.rules.support.QueryWindow.POSSIBLE;
import static ru.akvine.zond.rules.support.QueryWindow.RESTRICTED;

/** Верхний уровень SQL или JPQL определяет, сколько строк материализует клиент. */
public final class SelectionVolume {
    private static final Set<String> MULTIPLE = Set.of("union", "intersect", "except", "minus");
    private static final Set<String> REFINEMENTS = Set.of("where", "having", "distinct", "group", "join",
            "qualify", "offset", "tablesample", "connect", "start", "pivot", "using");

    private SelectionVolume() {
    }

    public static QueryWindow at(Expression expression) {
        List<String> queries = QueryVariants.resolve(expression);
        if (queries.isEmpty()) {
            return null;
        }
        boolean bounded = false;
        boolean filtered = false;
        boolean loaded = false;
        for (String text : queries) {
            QueryWindow variant = sql(SqlTokens.parse(text));
            if (variant == null) {
                return null;
            }
            bounded |= variant == RESTRICTED || variant == POSSIBLE;
            loaded |= variant != RESTRICTED;
            filtered |= variant == MATCHING;
        }
        if (!loaded) {
            return RESTRICTED;
        }
        if (bounded) {
            return POSSIBLE;
        }
        return filtered ? MATCHING : ALL;
    }

    public static QueryWindow sql(SqlTokens tokens) {
        return sql(tokens, 0);
    }

    public static QueryWindow sql(SqlTokens tokens, int depth) {
        int command = tokens.command();
        if (!tokens.singleStatement() || !(tokens.is(command, "select") || tokens.is(command, "from"))) {
            return null;
        }
        if (QueryWindow.restricted(tokens)) {
            return RESTRICTED;
        }
        int from = tokens.find(command, 0, "from");
        if (from < 0 || !tokens.has(from + 1)) {
            return null;
        }
        if (tokens.is(from + 1, "dual") || SelectionBounds.scalar(tokens, command, from)
                || SelectionBounds.rowNumber(tokens, from) || SelectionBounds.inherited(tokens, command, from, depth)) {
            return RESTRICTED;
        }
        boolean filtered = tokens.is(from + 1, "(") || tokens.is(0, "with");
        boolean variable = false;
        for (int i = command + 1; i < tokens.size(); i++) {
            if (tokens.depth(i) != 0 || tokens.is(i - 1, ".")) {
                continue;
            }
            String word = tokens.symbol(i);
            if (MULTIPLE.contains(word)) {
                return MATCHING;
            }
            variable |= word.equals("percent") || word.equals("with") && tokens.is(i + 1, "ties");
            filtered |= REFINEMENTS.contains(word);
        }
        return variable ? POSSIBLE : filtered ? MATCHING : ALL;
    }
}
