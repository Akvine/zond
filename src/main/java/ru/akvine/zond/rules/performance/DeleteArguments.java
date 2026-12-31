package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.List;
import java.util.Set;

/** Верхняя граница переданных значений по всем известным вызовам, включая обёртки DAO. */
public final class DeleteArguments {
    private static final Set<String> COPIES = Set.of("ArrayList", "LinkedList", "HashSet", "LinkedHashSet", "TreeSet");
    private static final Set<String> VIEWS = Set.of("unmodifiableSet", "unmodifiableList", "unmodifiableCollection");
    private final CallGraph.Invocations entries;
    private final CallGraph.Invocations contracts;

    public DeleteArguments(List<SourceFile> sources) {
        entries = CallGraph.unambiguousInvocations(sources);
        contracts = CallGraph.contractInvocations(sources);
    }

    public boolean small(Expression input, Node site) {
        return new Search().bounded(input, site, 0);
    }

    public boolean small(MethodDeclaration method, int index) {
        return new Search().all(method, index, 0, true);
    }

    public boolean nonNull(MethodDeclaration method, int index) {
        return new Search().all(method, index, 0, false);
    }

    public final class Search {
        private int remaining = 96;

        public boolean bounded(Expression input, Node site, int depth) {
            if (depth > 6 || --remaining < 0) {
                return false;
            }
            if (IterationBounds.isSmallSource(input) || GuardedSize.smallSource(input, site)) {
                return true;
            }
            Expression value = LocalTypes.initialExpression(input);
            if (value instanceof ObjectCreationExpr copy && copy.getArguments().size() == 1
                    && COPIES.contains(copy.getType().getNameAsString())
                    && LibraryTypes.compatible(copy.getType(), "java.util." + copy.getType().getNameAsString())
                    && LocalTypes.isolatedInitializer(copy, input)) {
                return bounded(copy.getArgument(0), copy, depth + 1);
            }
            if (value instanceof MethodCallExpr call && call.getArguments().size() == 1
                    && (VIEWS.contains(call.getNameAsString()) && LibrarySymbols.on(call, "java.util.Collections")
                    || call.getNameAsString().equals("copyOf")
                    && (LibrarySymbols.on(call, "java.util.List") || LibrarySymbols.on(call, "java.util.Set")))) {
                return bounded(call.getArgument(0), call, depth + 1);
            }
            if (LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter parameter
                    && !ConstantValues.isReassigned(parameter)
                    && parameter.getParentNode().orElse(null) instanceof MethodDeclaration target) {
                return all(target, target.getParameters().indexOf(parameter), depth + 1, true);
            }
            return false;
        }

        public boolean all(MethodDeclaration method, int index, int depth, boolean collection) {
            if (index < 0 || depth > 6 || remaining <= 0) {
                return false;
            }
            CallGraph.Invocations callers = method.getBody().isEmpty() ? contracts : entries;
            List<CallGraph.Invocation> invocations = callers.uniqueCallsTo(method);
            boolean reached = false;
            for (CallGraph.Invocation invocation : invocations) {
                MethodCallExpr site = invocation.site();
                if (site.getArguments().size() <= index || --remaining < 0) {
                    return false;
                }
                if (!RepeatedExecutions.active(site)) {
                    continue;
                }
                reached = true;
                Expression argument = site.getArgument(index);
                if (collection ? !bounded(argument, site, depth) : new ArgumentFacts().nullness(argument).orElse(true)) {
                    return false;
                }
            }
            return reached;
        }
    }
}
