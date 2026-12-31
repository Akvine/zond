package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.QueryFragments;
import ru.akvine.zond.rules.support.QueryNumbers;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.SqlParameterBinding;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Берём смещение из самого SELECT. Размер страницы, комментарии, строки и параметры условий не являются смещением. */
public final class OffsetQueries {
    private static final Pattern CANDIDATE = Pattern.compile("(?i)\\b(?:offset|limit)\\b");
    private static final String OFFSET = "OFFSET в запросе";

    private OffsetQueries() {
    }

    public record Window(String text, Expression input, QueryNumbers numbers) {
    }

    public static List<PageOffset> find(SourceFile source) {
        List<PageOffset> results = new ArrayList<>();
        for (Window window : windows(source)) {
            collect(window.text(), window.input(), window.numbers(), results);
        }
        return results;
    }

    public static List<Window> windows(SourceFile source) {
        List<Window> results = new ArrayList<>();
        for (SqlSources.Query query : SqlSources.javaQueries(source)) {
            Node node = query.node().orElse(null);
            if (node instanceof Expression input && CANDIDATE.matcher(query.text()).find()) {
                results.add(new Window(query.text(), input, null));
            }
        }
        // При конкатенации с номером страницы полного текста до запуска нет.
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (call.getArguments().isEmpty() || !accepts(call)) {
                continue;
            }
            Expression input = call.getArgument(0);
            if (input.isLiteralExpr() || !QueryVariants.resolve(input).isEmpty()) {
                continue;
            }
            QueryNumbers numbers = new QueryNumbers();
            QueryVariants variants = new QueryVariants(ignored -> QueryFragments.text("__zond_fragment__"), numbers);
            for (String text : variants.atUse(input)) {
                if (CANDIDATE.matcher(text).find()) {
                    results.add(new Window(text, input, numbers));
                }
            }
        }
        return results;
    }

    public static boolean accepts(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "prepareStatement", "createNativeQuery", "createQuery", "createSelectionQuery", "createSQLQuery" -> true;
            case "query", "queryForList", "queryForObject", "queryForMap", "queryForStream", "queryForRowSet",
                    "execute", "executeQuery", "sql" -> SqlSources.jdbc(call);
            default -> false;
        };
    }

    public static void collect(String text, Expression input, QueryNumbers numbers, List<PageOffset> results) {
        SqlTokens tokens = SqlTokens.parse(text);
        int start = tokens.command();
        if (!tokens.is(start, "select") || !tokens.singleStatement()) {
            return;
        }
        MethodCallExpr call = input.getParentNode().orElse(null) instanceof MethodCallExpr parent ? parent : null;
        for (int i = start + 1; i < tokens.size(); i++) {
            boolean limit = tokens.is(i, "limit");
            if (tokens.is(i, "offset") || limit) {
                for (int position : OffsetExpression.inputs(tokens, i + 1, limit)) {
                    bind(text, tokens, position, input, call, numbers, results);
                }
            }
        }
    }

    public static void bind(String text, SqlTokens tokens, int index, Expression input, MethodCallExpr call,
                            QueryNumbers numbers, List<PageOffset> results) {
        if (!tokens.has(index)) {
            return;
        }
        String token = tokens.symbol(index);
        Expression number = numbers == null ? null : numbers.expression(token);
        if (number != null) {
            results.add(new PageOffset(call == null ? input : call, number, OFFSET, false));
            return;
        }
        if (!token.startsWith(":") && !token.startsWith("?")) {
            return;
        }
        SqlParameterBinding binding = SqlParameterBinding.identify(
                SqlLexer.mask(text), tokens.tokens().get(index).start());
        if (binding == null) {
            return;
        }
        List<SqlParameterBinding.Use> uses = call == null ? List.of() : binding.values(call);
        if (uses.isEmpty()) {
            results.add(new PageOffset(call == null ? input : call, null, OFFSET, false));
            return;
        }
        for (SqlParameterBinding.Use use : uses) {
            results.add(new PageOffset(use.execution(), use.value(), OFFSET, false));
        }
    }
}
