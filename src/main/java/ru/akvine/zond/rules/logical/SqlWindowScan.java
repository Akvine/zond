package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.JpaQueryWindows;
import ru.akvine.zond.rules.performance.OffsetExpression;
import ru.akvine.zond.rules.performance.OffsetQueries;
import ru.akvine.zond.rules.performance.PageOffset;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.QueryOptions;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Собирает позицию и ORDER BY из одного варианта SQL или одного исполняемого JPA Query. */
public final class SqlWindowScan {
    private static final Set<String> FACTORIES = Set.of("createQuery", "createNativeQuery", "createSelectionQuery",
            "createSQLQuery");
    private final Map<Node, Finding> findings = new IdentityHashMap<>();

    public record Finding(Node origin, boolean jpa, boolean conditional) {
    }

    public List<Finding> inspect(SourceFile source) {
        for (OffsetQueries.Window window : OffsetQueries.windows(source)) {
            inspect(window);
        }
        JpaQueryWindows jpa = new JpaQueryWindows(source);
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (call.getNameAsString().equals("setFirstResult") && call.getArguments().size() == 1
                    && call.getScope().isPresent() && PageOffset.jpa(call)) {
                jpa.add(call);
            }
        }
        QueryOptions options = new QueryOptions(source);
        for (PageOffset usage : jpa.reads(source)) {
            if (usage.site() instanceof MethodCallExpr call && ActiveInvocations.active(call) && positive(usage.value())
                    && options.root(call.getScope().orElseThrow()) instanceof MethodCallExpr factory
                    && FACTORIES.contains(factory.getNameAsString()) && !factory.getArguments().isEmpty()) {
                List<String> queries = QueryVariants.resolve(factory.getArgument(0));
                if (queries.stream().anyMatch(SqlWindowScan::unordered)) {
                    findings.put(call, new Finding(call, true, queries.size() > 1));
                }
            }
        }
        return new ArrayList<>(findings.values());
    }

    public static boolean unordered(String query) {
        SqlTokens tokens = SqlTokens.parse(query);
        return (tokens.is(tokens.command(), "select") || tokens.is(0, "from"))
                && tokens.singleStatement() && !SqlPageOrder.ordered(tokens);
    }

    public void inspect(OffsetQueries.Window window) {
        Expression input = window.input();
        MethodCallExpr call = input.getParentNode().orElse(null) instanceof MethodCallExpr parent ? parent : null;
        if (call == null ? TestClasses.isInside(input) : !ActiveInvocations.active(call)) {
            return;
        }
        SqlTokens sql = SqlTokens.parse(window.text());
        int select = sql.command();
        if (!sql.singleStatement() || !sql.is(select, "select") || SqlPageOrder.ordered(sql)) {
            return;
        }
        int from = sql.find(select + 1, 0, "from");
        if (from < 0) {
            return;
        }
        for (int i = from + 1; i < sql.size(); i++) {
            boolean limit = sql.is(i, "limit");
            if (sql.depth(i) != 0 || !limit && !sql.is(i, "offset") || sql.is(i - 1, ".")) {
                continue;
            }
            for (int position : OffsetExpression.inputs(sql, i + 1, limit)) {
                if (positive(window, sql, position, call)) {
                    boolean conditional = window.text().contains("__zond_fragment__")
                            || QueryVariants.resolve(input).size() > 1;
                    findings.put(input, new Finding(input, false, conditional));
                    return;
                }
            }
        }
    }

    public static boolean positive(OffsetQueries.Window window, SqlTokens sql, int index, MethodCallExpr call) {
        String token = sql.symbol(index);
        if (token.startsWith(":") || token.startsWith("?") || window.numbers() != null
                && window.numbers().expression(token) != null) {
            List<PageOffset> bindings = new ArrayList<>();
            OffsetQueries.bind(window.text(), sql, index, window.input(), call, window.numbers(), bindings);
            return bindings.isEmpty() || bindings.stream().anyMatch(use -> positive(use.value()));
        }
        return SqlPageOrder.offset(token);
    }

    public static boolean positive(Expression value) {
        return value == null || !(ConstantValues.evaluate(value).orElse(null) instanceof Number number)
                || number.longValue() > 0;
    }
}
