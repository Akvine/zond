package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Set;

/** Верхняя граница одной страницы. Обход всех страниц через nextPageable этим числом не ограничен. */
public final class PageCardinality {
    private static final Set<String> NAVIGATION = Set.of("next", "previousOrFirst", "first", "withSort", "withPage");
    private static final long UNKNOWN = -1;
    private static final int MAX_DEPTH = 10;

    private PageCardinality() {
    }

    public static long rows(MethodCallExpr query) {
        if (query.getArguments().isEmpty() || query.getScope().isEmpty()
                || !SpringDataTypes.receiver(query.getScope().get())) {
            return UNKNOWN;
        }
        MethodDeclaration method = Types.declaration(query).orElse(null);
        if (method != null && (method.getBody().isPresent() || !QueryWindow.pageResult(method.getType()))) {
            return UNKNOWN;
        }
        if (method == null && !query.getNameAsString().equals("findAll")) {
            return UNKNOWN;
        }
        long size = UNKNOWN;
        for (int i = 0; i < query.getArguments().size(); i++) {
            if (method != null && (method.getParameters().size() <= i
                    || !RepositoryPagination.special(method.getParameter(i).getType()).equals("Pageable"))) {
                continue;
            }
            long limit = pageSize(query.getArgument(i), 0);
            if (limit > 0) {
                if (size != UNKNOWN) {
                    return UNKNOWN;
                }
                size = limit;
            }
        }
        return size;
    }

    public static long pageSize(Expression value, int depth) {
        if (depth >= MAX_DEPTH) {
            return UNKNOWN;
        }
        Expression source = LocalTypes.initialExpression(value);
        if (source.isConditionalExpr()) {
            long left = pageSize(source.asConditionalExpr().getThenExpr(), depth + 1);
            long right = pageSize(source.asConditionalExpr().getElseExpr(), depth + 1);
            return left < 0 || right < 0 ? UNKNOWN : Math.max(left, right);
        }
        if (!(source instanceof MethodCallExpr call)) {
            return UNKNOWN;
        }
        PageRequestCall request = PageRequestCall.of(call);
        if (request != null) {
            long size = ceiling(request.size());
            return size > 0 && size <= Integer.MAX_VALUE ? size : UNKNOWN;
        }
        if (NAVIGATION.contains(call.getNameAsString()) && call.getScope().isPresent()) {
            return pageSize(call.getScope().get(), depth + 1);
        }
        return UNKNOWN;
    }

    /** Запрос с неположительным размером не вернёт страницу, отрицательное значение не считаем нулём. */
    public static long ceiling(Expression value) {
        Expression argument = LocalTypes.initialExpression(value);
        if (argument instanceof MethodCallExpr call && call.getArguments().size() == 2
                && call.getNameAsString().equals("min")
                && (LibrarySymbols.on(call, "java.lang.Math") || LibrarySymbols.on(call, "java.lang.Integer")
                || LibrarySymbols.on(call, "java.lang.Long"))) {
            long first = IterationBounds.nonNegative(call.getArgument(0));
            long second = IterationBounds.nonNegative(call.getArgument(1));
            return first < 0 || second < 0 ? Math.max(first, second) : Math.min(first, second);
        }
        return IterationBounds.nonNegative(argument);
    }
}
