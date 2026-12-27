package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Тексты запросов проекта: строки Java-кода (@Query, jdbcTemplate, createQuery; литералы, склеенные через +)
 * и операторы мапперов MyBatis. Тесты не считаются.
 */
@UtilityClass
public class QueryTexts {
    // Похоже на запрос, а не на сообщение: SELECT ... FROM, UPDATE ... SET, DELETE FROM
    private static final Pattern QUERY = Pattern.compile(
            "(?is).*\\b(select\\b.*\\bfrom|update\\b.*\\bset|delete\\s+from|insert\\s+into)\\b.*");

    /**
     * @param node литерал в Java-коде; пусто для запроса из маппера MyBatis
     */
    public record QueryText(Path file, int line, String text, Optional<Node> node, boolean nativeSql) {
    }

    public record Index(List<QueryText> queries) {
    }

    public Optional<String> constant(Expression expression) {
        return new QueryConstants().resolve(expression);
    }

    public List<QueryText> of(ScanContext context) {
        List<SqlSources.Query> executed = SqlSources.of(context);
        return context.indexes().module(Index.class, () -> new Index(collect(context, executed))).queries();
    }

    public record Location(Path file, int line, String text) {}

    public List<QueryText> collect(ScanContext context, List<SqlSources.Query> executed) {
        Map<Location, QueryText> queries = new LinkedHashMap<>();
        for (SourceFile source : context.sources()) {
            if (TestPaths.isTest(source.path())) {
                continue;
            }
            Set<Node> otherSources = null;
            for (StringLiterals.LiteralText literal : StringLiterals.findComplete(source.unit())) {
                if (!QUERY.matcher(literal.text()).matches() || TestClasses.isInside(literal.node())
                        || SqlSources.usedFragment(literal.node())) {
                    continue;
                }
                if (otherSources == null) {
                    otherSources = QueryDialects.otherSources(source);
                }
                if (!QueryDialects.otherLiteral(literal.node(), otherSources)) {
                    int line = literal.node().getBegin().map(position -> position.line).orElse(1);
                    queries.put(new Location(source.path(), line, literal.text()),
                            new QueryText(source.path(), line, literal.text(), Optional.of(literal.node()), true));
                }
            }
        }
        for (SqlSources.Query query : executed) {
            queries.put(new Location(query.file(), query.line(), query.text()),
                    new QueryText(query.file(), query.line(), query.text(), query.node(), query.nativeSql()));
        }
        return List.copyOf(queries.values());
    }
}
