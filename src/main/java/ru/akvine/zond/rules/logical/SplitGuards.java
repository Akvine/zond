package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.FullMatchChecks;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.text.TextSearch;
import ru.akvine.zond.rules.support.text.TextValues;

import java.util.Set;

/** Связывает проверку исходного текста или длины другого разбиения с конкретным чтением массива. */
public record SplitGuards(Node access, SplitOperation operation, long index, SplitSources sources) {
    private static final Set<String> FRAGMENTS = Set.of("contains", "startsWith", "endsWith", "equals");

    public boolean proven() {
        if (operation.delimiter() == null || operation.limit() == null || operation.exceedsLimit(index)) {
            return false;
        }
        if (Guards.isProven(access, this::sufficient, call -> false)) {
            return true;
        }
        return !operation.keepsTail(index) && Guards.isProven(access, this::noTrailingDelimiter, call -> false)
                && Guards.isProven(access, (condition, truth) -> matches(condition, truth, true), call -> false);
    }

    public boolean sufficient(Expression condition, boolean truth) {
        if (condition instanceof BinaryExpr comparison
                && MinimumLength.atLeast(comparison, truth, this::compatibleLength, index + 1, true)) {
            return true;
        }
        return matches(condition, truth, operation.keepsTail(index));
    }

    public boolean compatibleLength(Expression size) {
        Expression array = MinimumLength.measuredArray(size);
        if (array == null) {
            return false;
        }
        SplitOperation other = sources.resolve(array);
        return other != null && operation.includeDelimiters() == other.includeDelimiters()
                && operation.delimiter().equals(other.delimiter()) && TextValues.same(operation.text(), other.text())
                && (operation.keepsTail(index) || Long.valueOf(0).equals(other.limit()));
    }

    public boolean noTrailingDelimiter(Expression check, boolean truth) {
        return !truth && check instanceof MethodCallExpr call && call.getNameAsString().equals("endsWith")
                && call.getScope().filter(scope -> TextValues.same(scope, operation.text())).isPresent()
                && call.getArguments().size() == 1
                && FullMatchChecks.string(call.getArgument(0)).filter(operation.delimiter().text()::equals).isPresent();
    }

    public boolean matches(Expression condition, boolean truth, boolean keep) {
        if (condition instanceof BinaryExpr comparison) {
            TextSearch found = TextSearch.successful(comparison, truth);
            return found != null && fragment(found.search(), TextSearch.literal(found.search().getArgument(0)), keep);
        }
        return truth && condition instanceof MethodCallExpr call && FRAGMENTS.contains(call.getNameAsString())
                && call.getArguments().size() == 1
                && fragment(call, FullMatchChecks.string(call.getArgument(0)).orElse(null), keep);
    }

    public boolean fragment(MethodCallExpr call, String part, boolean keep) {
        if (part == null || part.isEmpty() || call.getScope().isEmpty()
                || !TextValues.preserves(call.getScope().orElseThrow(), operation.text(), part)) {
            return false;
        }
        String delimiter = operation.delimiter().text();
        if (delimiter.length() > 1) {
            // На стыке с контекстом многосимвольные разделители могут перекрываться.
            return keep && operation.separators(index) == 1 && part.contains(delimiter);
        }
        int count = operation.delimiter().count(part, keep ? -1 : 0, false);
        return count > operation.separators(index);
    }
}
