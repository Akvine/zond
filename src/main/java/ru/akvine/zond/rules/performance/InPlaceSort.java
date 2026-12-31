package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** У сортировки диапазона конечный индекс исключён. У List.sort первый аргумент является компаратором. */
public record InPlaceSort(MethodCallExpr site, Expression input, boolean array,
                          Expression from, Expression to, Expression comparator) {
    private static final Set<String> READ_ONLY = Set.of("unmodifiableList", "emptyList", "singletonList", "nCopies");

    public static InPlaceSort find(MethodCallExpr site) {
        String name = site.getNameAsString();
        int count = site.getArguments().size();
        if (count < 1 || count > 4 || !(name.equals("sort") || name.equals("parallelSort"))
                || !ActiveInvocations.active(site)) {
            return null;
        }
        Expression first = Nodes.unwrap(site.getArgument(0));
        boolean collections = name.equals("sort") && count <= 2 && LibrarySymbols.on(site, "java.util.Collections");
        if (LibrarySymbols.on(site, "java.util.Arrays") && (!collections || !LinearSources.isList(first))) {
            Expression from = count > 2 ? site.getArgument(1) : null;
            Expression to = count > 2 ? site.getArgument(2) : null;
            if (from != null && shortRange(from, to)) {
                return null;
            }
            return new InPlaceSort(site, first, true, from, to, count % 2 == 0 ? site.getArgument(count - 1) : null);
        }
        if (collections) {
            return list(site, first, count == 2 ? site.getArgument(1) : null);
        }
        if (count != 1 || !name.equals("sort") || site.getScope().isEmpty()) {
            return null;
        }
        Expression receiver = Nodes.unwrap(site.getScope().get());
        return LinearSources.isList(receiver) || receiver instanceof MethodCallExpr call && MembershipSources.isView(call)
                ? list(site, receiver, first) : null;
    }

    public static InPlaceSort list(MethodCallExpr site, Expression list, Expression comparator) {
        if (LocalTypes.initialExpression(list) instanceof MethodCallExpr call) {
            String name = call.getNameAsString();
            if ((name.equals("of") || name.equals("copyOf")) && LibrarySymbols.on(call, "java.util.List")
                    || READ_ONLY.contains(name) && LibrarySymbols.on(call, "java.util.Collections")
                    || name.equals("toList") && call.getArguments().isEmpty()) {
                return null;
            }
        }
        return new InPlaceSort(site, list, false, null, null, comparator);
    }

    public static boolean shortRange(Expression from, Expression to) {
        Object lower = ConstantValues.evaluate(from).orElse(null);
        Object upper = ConstantValues.evaluate(to).orElse(null);
        return lower instanceof Number start && upper instanceof Number end
                && end.longValue() - start.longValue() <= IterationBounds.SMALL_INPUT;
    }

    public boolean covers(Node root) {
        return from == null || IterationBounds.nonNegative(from) == 0
                && LocalTypes.initialExpression(to) instanceof FieldAccessExpr length
                && length.getNameAsString().equals("length") && LocalTypes.aliasRoot(length.getScope()).orElse(null) == root;
    }

    public boolean natural() {
        if (comparator == null) {
            return true;
        }
        Expression value = LocalTypes.initialExpression(comparator);
        return value.isNullLiteralExpr() || value instanceof MethodCallExpr call
                && call.getNameAsString().equals("naturalOrder") && LibrarySymbols.on(call, "java.util.Comparator");
    }
}
