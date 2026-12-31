package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.models.IncompleteMethod;
import ru.akvine.zond.models.SourceFile;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * Передаёт предусловие от закрытого метода к каждому месту вызова.
 * По ребру переносится только неизменённый параметр String. Обработчик может защищать и вычисленное значение.
 */
public final class CallerGuards {
    public static final int MAX_DEPTH = 6;
    public static final int MAX_SITES = 128;
    private final CallGraph.Invocations incoming;
    private final Map<MethodDeclaration, List<CallGraph.Invocation>> callers = new IdentityHashMap<>();
    private final Map<CompilationUnit, SourceFile> units = new IdentityHashMap<>();

    public CallerGuards(List<SourceFile> files) {
        incoming = CallGraph.unambiguousInvocations(files);
        for (SourceFile file : files) {
            units.put(file.unit(), file);
        }
    }

    public Optional<SourceFile> sourceOf(Node node) {
        return node.findCompilationUnit().map(units::get);
    }

    public boolean proven(MethodCallExpr site, Expression input, Set<String> failures,
                          BiPredicate<MethodCallExpr, Expression> valid) {
        return new Traversal(failures, valid).protectedAt(site, input, 0);
    }

    public final class Traversal {
        private final Set<String> failures;
        private final BiPredicate<MethodCallExpr, Expression> valid;
        private int remaining = MAX_SITES;

        public Traversal(Set<String> failures, BiPredicate<MethodCallExpr, Expression> valid) {
            this.failures = failures;
            this.valid = valid;
        }

        public boolean protectedAt(MethodCallExpr site, Expression input, int depth) {
            if (depth >= MAX_DEPTH || remaining <= 0) {
                return false;
            }
            MethodDeclaration method = site.findAncestor(MethodDeclaration.class).orElse(null);
            if (method == null || !method.isPrivate() || Nodes.isInNestedScope(site, method)) {
                return false;
            }
            List<CallGraph.Invocation> entries = callsTo(method);
            if (entries.isEmpty() || entries.size() > remaining) {
                return false;
            }
            remaining -= entries.size();
            int index = parameterIndex(method, input);
            for (CallGraph.Invocation edge : entries) {
                MethodCallExpr call = edge.site();
                if (caught(call, failures)) {
                    continue;
                }
                Expression argument = index >= 0 && index < call.getArguments().size() ? call.getArgument(index) : null;
                if (argument != null && valid.test(call, argument)) {
                    continue;
                }
                if (!protectedAt(call, argument, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
    }

    public static boolean caught(Node site, Set<String> failures) {
        return CodeContexts.catchingClause(site, failures).filter(handler -> {
            Node boundary = handler.getParentNode().orElse(null);
            return !CodeContexts.isDeferred(site, boundary) && !Nodes.isInNestedScope(site, boundary);
        }).isPresent();
    }

    public static int parameterIndex(MethodDeclaration method, Expression input) {
        if (input == null || !(LocalTypes.aliasRoot(input).orElse(null) instanceof Parameter parameter)
                || parameter.getParentNode().orElse(null) != method || parameter.isVarArgs()
                || ConstantValues.isReassigned(parameter) || !LibraryTypes.isType(parameter.getType(), "java.lang.String")) {
            return -1;
        }
        return method.getParameters().indexOf(parameter);
    }

    public List<CallGraph.Invocation> callsTo(MethodDeclaration method) {
        return callers.computeIfAbsent(method, this::knownCalls);
    }

    public List<CallGraph.Invocation> knownCalls(MethodDeclaration method) {
        if (!method.isPrivate() || method.isAnnotationPresent("Override") || method.isAnnotationPresent("Async")
                || CodeContexts.isCalledByFramework(method) || ReflectiveCalls.external(method)) {
            return List.of();
        }
        SourceFile source = units.get(method.findCompilationUnit().orElse(null));
        if (source == null) {
            return List.of();
        }
        String name = method.getNameAsString();
        IncompleteMethod fragment = IncompleteMethod.of(source.unit());
        if (fragment.contains(method) || fragment.mentions(name)) {
            return List.of();
        }
        for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
            if (reference.getIdentifier().equals(name)) {
                return List.of();
            }
        }
        List<CallGraph.Invocation> entries = incoming.uniqueCallsTo(method);
        if (entries.isEmpty() || entries.size() > MAX_SITES) {
            return List.of();
        }
        Set<MethodCallExpr> resolved = Collections.newSetFromMap(new IdentityHashMap<>());
        for (CallGraph.Invocation entry : entries) {
            resolved.add(entry.site());
        }
        int count = method.getParameters().size();
        boolean varargs = count > 0 && method.getParameter(count - 1).isVarArgs();
        ReflectiveCalls reflective = ReflectiveCalls.of(source);
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (reflective.targets(call).stream().anyMatch(target -> target == method)) {
                return List.of();
            }
            if (name.equals(call.getNameAsString()) && (varargs || count == call.getArguments().size())
                    && !resolved.contains(call)) {
                return List.of();
            }
        }
        return entries;
    }
}
