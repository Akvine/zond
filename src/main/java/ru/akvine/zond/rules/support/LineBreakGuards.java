package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;

/** Доказывает отсутствие каждого разделителя отдельно. Одной проверки LF недостаточно. */
public final class LineBreakGuards {
    private LineBreakGuards() {
    }

    public static boolean singleLine(NameExpr usage) {
        if (!LoggedText.string(usage)) {
            return false;
        }
        return excludes(usage, LineBreakPattern.CR) && excludes(usage, LineBreakPattern.LF);
    }

    public static boolean excludes(NameExpr use, int separator) {
        return Guards.guardedByBranch(use,
                (test, truth) -> (excluded(test, truth, use) & separator) != 0);
    }

    public static int excluded(Expression test, boolean truth, NameExpr use) {
        if (test instanceof BinaryExpr check) {
            return absentIndex(check, truth, use);
        }
        if (!(test instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return 0;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        String method = call.getNameAsString();
        if (call.getArguments().isEmpty() && scope instanceof MethodCallExpr matcher
                && matcher.getNameAsString().equals("matcher") && matcher.getArguments().size() == 1
                && same(matcher.getArgument(0), use)) {
            String pattern = matcher.getScope().flatMap(FullMatchChecks::pattern).orElse(null);
            if (pattern != null && method.equals("find") && !truth) {
                return LineBreakPattern.removedBy(pattern);
            }
            return pattern != null && method.equals("matches") && truth
                    ? LineBreakPattern.excludedByFullMatch(pattern) : 0;
        }
        if (call.getArguments().isEmpty() && method.equals("isEmpty") && truth && same(scope, use)) {
            return LineBreakPattern.BOTH;
        }
        if (call.getArguments().size() != 1) {
            return 0;
        }
        Expression argument = Nodes.unwrap(call.getArgument(0));
        if (truth && (method.equals("equals") || method.equals("equalsIgnoreCase"))) {
            if (same(scope, use)) {
                return excludedByConstant(argument);
            }
            return same(argument, use) ? excludedByConstant(scope) : 0;
        }
        if (!same(scope, use)) {
            return 0;
        }
        if (!truth && method.equals("contains")) {
            return LineBreakPattern.literal(LogBindings.text(argument).orElse(""));
        }
        return truth && method.equals("matches") ? LogBindings.text(argument)
                .map(LineBreakPattern::excludedByFullMatch).orElse(0) : 0;
    }

    public static int excludedByConstant(Expression expression) {
        return LogBindings.text(expression).map(value -> LineBreakPattern.BOTH & ~LineBreakPattern.present(value))
                .orElse(0);
    }

    public static boolean same(Expression test, NameExpr use) {
        return LocalTypes.aliasReference(test) instanceof NameExpr name
                && LocalTypes.aliasReference(use) instanceof NameExpr target && AssertedValues.sameValue(name, target);
    }

    public static int absentIndex(BinaryExpr test, boolean truth, NameExpr use) {
        Expression left = Nodes.unwrap(test.getLeft());
        Expression right = Nodes.unwrap(test.getRight());
        boolean reversed = right instanceof MethodCallExpr;
        if (!((reversed ? right : left) instanceof MethodCallExpr search)
                || !search.getNameAsString().equals("indexOf") && !search.getNameAsString().equals("lastIndexOf")
                || search.getArguments().size() != 1 || search.getScope().filter(scope -> same(scope, use)).isEmpty()) {
            return 0;
        }
        Long n = ConstantOperations.number(reversed ? left : right);
        if (n == null) {
            return 0;
        }
        boolean missing = switch (test.getOperator()) {
            case EQUALS -> truth && n == -1;
            case NOT_EQUALS -> !truth && n == -1;
            case LESS -> reversed ? !truth && n == -1 : truth && n == 0;
            case GREATER -> reversed ? truth && n == 0 : !truth && n == -1;
            case LESS_EQUALS -> reversed ? !truth && n == 0 : truth && n == -1;
            case GREATER_EQUALS -> reversed ? truth && n == -1 : !truth && n == 0;
            default -> false;
        };
        if (!missing) {
            return 0;
        }
        String text = LoggedText.text(search.getArgument(0));
        return text == null ? 0 : LineBreakPattern.literal(text);
    }
}
