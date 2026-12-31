package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;

import java.util.List;

/** Проверяет фактические int на входе в Spring Data. Само смещение вычисляется в long. */
public final class PageLimits {
    private final ActiveInvocations entries;

    public PageLimits(List<SourceFile> sources) {
        this.entries = new ActiveInvocations(sources);
    }

    public enum Failure {
        NEGATIVE_NUMBER, NON_POSITIVE_SIZE, OVERFLOW
    }

    public record Issue(Failure failure, List<MethodCallExpr> route) {
    }

    public Issue inspect(MethodCallExpr site) {
        PageRequestCall request = PageRequestCall.of(site);
        if (request == null && !navigation(site) || !ActiveInvocations.active(site)
                || CodeContexts.handlesRuntimeFailure(site, "IllegalArgumentException")) {
            return null;
        }
        return entries.first(site, route -> {
            InvocationNumbers numbers = entries.arguments(site, route);
            if (numbers == null) {
                return null;
            }
            Failure failure = failure(site, request, numbers);
            return failure == null ? null : new Issue(failure, route.stream().map(CallGraph.Invocation::site).toList());
        });
    }

    public static boolean navigation(MethodCallExpr site) {
        if (site.getScope().isEmpty() || !(site.getNameAsString().equals("next") && site.getArguments().isEmpty()
                || site.getNameAsString().equals("withPage") && site.getArguments().size() == 1)) {
            return false;
        }
        Expression scope = site.getScope().get();
        return PageRole.libraryPage(scope) || factory(scope, 0);
    }

    public static boolean factory(Expression input, int depth) {
        if (depth >= 8 || !(LocalTypes.initialExpression(input) instanceof MethodCallExpr call)) {
            return false;
        }
        return PageRequestCall.of(call) != null || switch (call.getNameAsString()) {
            case "next", "previousOrFirst", "withSort", "withPage", "first" ->
                    call.getScope().isPresent() && factory(call.getScope().get(), depth + 1);
            default -> false;
        };
    }

    public static Failure failure(MethodCallExpr site, PageRequestCall request, InvocationNumbers numbers) {
        if (request == null && site.getNameAsString().equals("next")) {
            Integer number = index(site.getScope().orElseThrow(), numbers, 0);
            return Integer.valueOf(Integer.MAX_VALUE).equals(number) ? Failure.OVERFLOW : null;
        }
        Expression page = request == null ? site.getArgument(0) : request.number();
        Integer number = page == null ? null : numbers.integer(page);
        if (number != null && number < 0) {
            return Failure.NEGATIVE_NUMBER;
        }
        Integer size = request == null ? null : numbers.integer(request.size());
        return size != null && size <= 0 ? Failure.NON_POSITIVE_SIZE : null;
    }

    public static Integer index(Expression input, InvocationNumbers numbers, int depth) {
        if (depth >= 8 || !(LocalTypes.initialExpression(input) instanceof MethodCallExpr call)) {
            return null;
        }
        PageRequestCall request = PageRequestCall.of(call);
        if (request != null) {
            Integer size = numbers.integer(request.size());
            if (size != null && size <= 0) {
                return null;
            }
            return request.number() == null ? Integer.valueOf(0) : numbers.integer(request.number());
        }
        if (call.getScope().isEmpty()) {
            return null;
        }
        if (call.getNameAsString().equals("withPage") && call.getArguments().size() == 1) {
            return numbers.integer(call.getArgument(0));
        }
        Integer current = index(call.getScope().get(), numbers, depth + 1);
        if (current == null || current < 0) {
            return null;
        }
        return switch (call.getNameAsString()) {
            case "next" -> current + 1;
            case "first" -> 0;
            case "previousOrFirst" -> Math.max(0, current - 1);
            case "withSort" -> current;
            default -> null;
        };
    }
}
