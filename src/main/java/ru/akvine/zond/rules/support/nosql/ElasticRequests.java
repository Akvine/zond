package ru.akvine.zond.rules.support.nosql;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.NumericTypes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Выделяет полностью построенный запрос Java API Client. Не додумывает конфигурацию внешних построителей. */
public final class ElasticRequests {
    private static final String REQUEST = "co.elastic.clients.elasticsearch.core.SearchRequest";
    private static final String CLIENT = "co.elastic.clients.elasticsearch.ElasticsearchClient";
    private static final String ASYNC = "co.elastic.clients.elasticsearch.ElasticsearchAsyncClient";
    private static final Set<String> TYPES = Set.of("SearchRequest", "ElasticsearchClient", "ElasticsearchAsyncClient");
    private static final PerSources<List<Query>> INDEX = new PerSources<>();

    public record Query(MethodCallExpr site, List<MethodCallExpr> options) {
        public boolean has(String name) {
            return argument(name).filter(value -> !value.isNullLiteralExpr()).isPresent();
        }

        public Optional<Expression> argument(String option) {
            for (MethodCallExpr call : options.reversed()) {
                if (call.getNameAsString().equals(option) && !call.getArguments().isEmpty()) {
                    return Optional.of(call.getArgument(0));
                }
            }
            return Optional.empty();
        }

        public Optional<Integer> number(String option, int fallback) {
            return has(option) ? argument(option).flatMap(NumericTypes::intConstant) : Optional.of(fallback);
        }

        /** В отличие от from или size, повторные sort и searchAfter добавляют элементы в тот же список. */
        public Optional<Integer> length(String option) {
            int length = 0;
            for (MethodCallExpr call : options) {
                if (!call.getNameAsString().equals(option)) {
                    continue;
                }
                for (Expression item : call.getArguments()) {
                    Expression value = LocalTypes.initialExpression(item);
                    if (value.isLambdaExpr() || value.isLiteralExpr() || ConstantValues.evaluate(value).isPresent()) {
                        length++;
                    } else if (value instanceof MethodCallExpr list && list.getNameAsString().equals("of")
                            && LibrarySymbols.on(list, "java.util.List")) {
                        length += list.getArguments().size();
                    } else {
                        return Optional.empty();
                    }
                }
            }
            return Optional.of(length);
        }
    }

    private ElasticRequests() {
    }

    public static List<Query> queries(Review scan) {
        return INDEX.get(scan.context().sources(), ElasticRequests::collect);
    }

    private static List<Query> collect(List<SourceFile> files) {
        List<Query> result = new ArrayList<>();
        for (SourceFile file : files) {
            if (file.nodesOf(ClassOrInterfaceType.class).stream().noneMatch(type -> TYPES.contains(type.getNameAsString()))
                    && file.unit().getImports().stream().noneMatch(item -> item.getNameAsString().startsWith(REQUEST))) {
                continue;
            }
            for (MethodCallExpr site : file.nodesOf(MethodCallExpr.class)) {
                Query query = read(site);
                if (query != null && !query.options().isEmpty() && !ConstantValues.isUnreachable(site, file.unit())) {
                    result.add(query);
                }
            }
        }
        return List.copyOf(result);
    }

    private static Query read(MethodCallExpr site) {
        String name = site.getNameAsString();
        if (name.equals("build") && site.getScope().isPresent() && site.getArguments().isEmpty()) {
            return new Query(site, ElasticBuilderSteps.options(site.getScope().get(), null));
        }
        if (site.getArguments().isEmpty() || !(site.getArgument(0) instanceof LambdaExpr lambda)
                || lambda.getParameters().size() != 1) {
            return null;
        }
        boolean factory = name.equals("of") && LibrarySymbols.qualified(site, REQUEST);
        boolean search = name.equals("search") && site.getScope().filter(receiver ->
                LibraryTypes.isType(receiver, CLIENT) || LibraryTypes.isType(receiver, ASYNC)).isPresent();
        if (!factory && !search) {
            return null;
        }
        Expression end = lambda.getExpressionBody().orElse(null);
        if (lambda.getBody() instanceof BlockStmt block && !block.getStatements().isEmpty()
                && block.getStatements().getLast().orElse(null) instanceof ReturnStmt result) {
            end = result.getExpression().orElse(null);
        }
        return end == null ? null : new Query(site, ElasticBuilderSteps.options(end, lambda));
    }
}
