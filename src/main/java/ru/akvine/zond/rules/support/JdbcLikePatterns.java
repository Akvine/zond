package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Шаблон LIKE передан отдельно от SQL. При неоднозначной привязке форму шаблона не угадываем. */
public final class JdbcLikePatterns {
    private static final DataKey<Map<String, Optional<Expression>>> BINDINGS = new DataKey<>() {};
    private static final Pattern PARAMETER = Pattern.compile(
            "(?i)\\s*(?:(?:lower|upper)\\s*\\(\\s*)?:([a-z_]\\w*)\\b");
    private static final Pattern LIKE = Pattern.compile("(?i)\\blike\\b");
    private static final Set<String> SOURCES = Set.of("MapSqlParameterSource", "HashMap", "LinkedHashMap", "TreeMap");

    private JdbcLikePatterns() {
    }

    public static List<Expression> patterns(SqlSources.Query query) {
        if (query.node().isEmpty() || !LIKE.matcher(query.text()).find()) {
            return List.of();
        }
        String text = SqlLexer.mask(query.text());
        Matcher matcher = LIKE.matcher(text);
        List<Expression> results = new ArrayList<>();
        while (matcher.find()) {
            leading(query.node().get(), text, matcher.end()).ifPresent(results::add);
        }
        return results;
    }

    public static Optional<Expression> leading(Node sql, String text, int offset) {
        Matcher parameter = PARAMETER.matcher(text).region(offset, text.length());
        if (!parameter.lookingAt() || !(sql.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || call.getArguments().size() < 2 || call.getArgument(0) != sql || !SqlSources.jdbc(call)
                || !(Nodes.unwrap(call.getArgument(1)) instanceof NameExpr usage)) {
            return Optional.empty();
        }
        String key = parameter.group(1);
        synchronized (usage) {
            if (usage.containsData(BINDINGS) && usage.getData(BINDINGS).containsKey(key)) {
                return usage.getData(BINDINGS).get(key);
            }
        }
        Optional<Expression> result = boundWildcard(usage, key);
        synchronized (usage) {
            if (!usage.containsData(BINDINGS)) {
                usage.setData(BINDINGS, new HashMap<>());
            }
            usage.getData(BINDINGS).put(key, result);
        }
        return result;
    }

    public static Optional<Expression> boundWildcard(NameExpr usage, String key) {
        VariableDeclarator variable = LocalTypes.stableLocal(usage).orElse(null);
        if (variable == null || !(variable.getInitializer().orElse(null) instanceof ObjectCreationExpr origin)
                || !SOURCES.contains(origin.getType().getNameAsString()) || !origin.getArguments().isEmpty()
                || origin.getAnonymousClassBody().isPresent()) {
            return Optional.empty();
        }
        BlockStmt block = variable.findAncestor(BlockStmt.class).orElse(null);
        if (block == null) {
            return Optional.empty();
        }
        Expression selected = null;
        for (NameExpr use : block.findAll(NameExpr.class, name -> name.getNameAsString().equals(usage.getNameAsString()))) {
            if (use == usage) {
                return Optional.ofNullable(selected);
            }
            if (LocalTypes.findDeclaration(use).orElse(null) != variable || Branches.areExclusive(use, usage)) {
                continue;
            }
            if (Nodes.isInNestedScope(use, block) || !(use.getParentNode().orElse(null) instanceof MethodCallExpr put)) {
                return Optional.empty();
            }
            if (put.getArguments().size() > 1 && put.getArgument(1) == use && SqlSources.jdbc(put)) {
                continue;
            }
            if (put.getScope().orElse(null) != use || !Evidence.named(put, "put", "addValue")
                    || put.getArguments().size() < 2 || !put.getArgument(0).isStringLiteralExpr()
                    || !(put.getParentNode().orElse(null) instanceof ExpressionStmt)) {
                return Optional.empty();
            }
            if (key.equals(put.getArgument(0).asStringLiteralExpr().asString())) {
                if (selected != null || !startsWithWildcard(put.getArgument(1))) {
                    return Optional.empty();
                }
                selected = put.getArgument(1);
            }
        }
        return Optional.empty();
    }

    public static boolean startsWithWildcard(Expression expression) {
        Expression first = Nodes.unwrap(expression);
        while (first instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
            first = Nodes.unwrap(binary.getLeft());
        }
        return first.isStringLiteralExpr() && first.asStringLiteralExpr().asString().startsWith("%");
    }
}
