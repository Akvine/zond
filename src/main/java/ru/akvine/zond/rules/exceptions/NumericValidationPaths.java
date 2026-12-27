package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.exceptions.NumericErrorResults.Failure;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.PropertyAccess;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Сопоставляет разбор в валидаторе и в конвертере по конкретному аргументу, свойству,
 * типу строки и преобразованиям над текстом. Учитывает направление вызовов.
 * Совпадение означает известную проверку, но не гарантирует, что она выполнена всегда.
 */
public final class NumericValidationPaths {
    private static final int EXPRESSION_DEPTH = 12;
    private static final int CALL_DEPTH = 4;
    private static final int MAX_SITES = 128;
    private static final Set<String> STRING_STEPS = Set.of("trim", "strip", "replace", "replaceAll", "split");
    private final CallGraph.Incoming incoming;
    private final NumericReadStability stability;
    private final NumericGuardFlow flow;
    private final Map<Node, List<Check>> checks = new IdentityHashMap<>();

    public NumericValidationPaths(List<SourceFile> files) {
        this.incoming = CallGraph.unambiguousIncoming(files);
        this.stability = new NumericReadStability(ProjectClasses.of(files));
        this.flow = new NumericGuardFlow(files);
    }

    public enum Validation {
        MISSING, POSSIBLE, PROVEN
    }

    public record Check(String parser, List<String> steps, MethodCallExpr site, boolean direct, Failure failure) {
    }

    public record Origin(Node root, List<String> steps, boolean unchanged) {
        public Origin(Node root, List<String> steps) {
            this(root, steps, true);
        }

        public Origin append(String step) {
            List<String> updated = new ArrayList<>(steps);
            updated.add(step);
            return new Origin(root, updated, unchanged);
        }

        public Origin followedBy(Origin tail) {
            List<String> updated = new ArrayList<>(steps);
            updated.addAll(tail.steps());
            return new Origin(root, updated, unchanged && tail.unchanged());
        }
    }

    public void remember(MethodCallExpr parse) {
        remember(parse, Failure.UNKNOWN);
    }

    public void remember(MethodCallExpr parse, boolean rejects) {
        remember(parse, rejects ? Failure.THROWN : Failure.UNKNOWN);
    }

    public void remember(MethodCallExpr parse, Failure failure) {
        if (parse.getArguments().size() == 1) {
            Origin origin = source(parse.getArgument(0), EXPRESSION_DEPTH);
            if (origin != null) {
                remember(new Check(NumberParsers.kind(parse), origin.steps(), parse, true,
                        origin.unchanged() ? failure : Failure.UNKNOWN),
                        origin, new IdentityHashMap<>(), CALL_DEPTH);
            }
        }
    }

    private void remember(Check check, Origin origin, Map<MethodCallExpr, Boolean> visited, int depth) {
        if (visited.size() >= MAX_SITES || visited.put(check.site(), Boolean.TRUE) != null) {
            return;
        }
        checks.computeIfAbsent(origin.root(), key -> new ArrayList<>()).add(check);
        if (depth <= 0 || !(origin.root() instanceof Parameter parameter)
                || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)) {
            return;
        }
        Failure propagated = propagate(check, method, origin);
        int index = method.getParameters().indexOf(parameter);
        for (CallGraph.Call caller : incoming.uniqueCallsTo(method)) {
            Origin outer = callerOrigin(caller.site(), index, origin);
            if (outer != null) {
                Check step = new Check(check.parser(), outer.steps(), caller.site(), false,
                        outer.unchanged() ? propagated : Failure.UNKNOWN);
                remember(step, outer, visited, depth - 1);
            }
        }
    }

    private Failure propagate(Check check, MethodDeclaration method, Origin origin) {
        if (check.failure() == Failure.UNKNOWN || check.failure() == Failure.NON_EMPTY) {
            return Failure.UNKNOWN;
        }
        if (!check.direct() && check.failure() == Failure.NON_NULL) {
            return origin.steps().contains("element") && stability.preserved(origin, check.site(), null)
                    ? Failure.NON_EMPTY : Failure.UNKNOWN;
        }
        return NumericGuardFlow.required(check.site(), method, check.direct())
                && stability.preserved(origin, check.site(), null) ? check.failure() : Failure.UNKNOWN;
    }

    /** Проверяем все пути через закрытые методы. Внешние вызовы и отложенные вычисления не считаем защищёнными. */
    public boolean handledByCallers(MethodCallExpr parse, Set<String> exceptions) {
        return handledByCallers(parse, exceptions, new IdentityHashMap<>(), CALL_DEPTH);
    }

    private boolean handledByCallers(MethodCallExpr site, Set<String> exceptions,
                                     Map<MethodCallExpr, Boolean> visited, int depth) {
        if (depth <= 0 || visited.size() >= MAX_SITES || visited.put(site, Boolean.TRUE) != null) {
            return false;
        }
        MethodDeclaration method = site.findAncestor(MethodDeclaration.class).orElse(null);
        if (method == null || !method.isPrivate() || !flow.callersKnown(method)
                || CodeContexts.isDeferred(site, method)) {
            return false;
        }
        List<CallGraph.Call> callers = incoming.uniqueCallsTo(method);
        if (callers.isEmpty() || !allSitesResolved(method, callers)) {
            return false;
        }
        for (CallGraph.Call call : callers) {
            MethodCallExpr use = call.site();
            boolean handled = CodeContexts.catchingClause(use, exceptions)
                    .filter(handler -> !CodeContexts.isDeferred(use, handler.getParentNode().orElse(null))).isPresent();
            if (!handled && !handledByCallers(use, exceptions, visited, depth - 1)) {
                return false;
            }
        }
        return true;
    }

    private boolean allSitesResolved(MethodDeclaration method, List<CallGraph.Call> callers) {
        return method.findCompilationUnit().filter(unit -> unit.findFirst(MethodCallExpr.class, call ->
                call.getNameAsString().equals(method.getNameAsString())
                        && (method.getParameters().size() == call.getArguments().size()
                        || method.getParameters().stream().anyMatch(Parameter::isVarArgs))
                        && callers.stream().noneMatch(edge -> edge.site() == call)).isEmpty()).isPresent();
    }

    public Validation assess(MethodCallExpr parse) {
        if (checks.isEmpty() || parse.getArguments().size() != 1) {
            return Validation.MISSING;
        }
        Origin origin = source(parse.getArgument(0), EXPRESSION_DEPTH);
        return origin == null ? Validation.MISSING : assess(NumberParsers.kind(parse), parse, origin,
                new IdentityHashMap<>(), CALL_DEPTH);
    }

    private Validation assess(String parser, MethodCallExpr site, Origin origin,
                              Map<MethodCallExpr, Boolean> visited, int depth) {
        if (visited.size() >= MAX_SITES || visited.put(site, Boolean.TRUE) != null) {
            return Validation.MISSING;
        }
        Validation local = localCheck(parser, site, origin);
        if (local == Validation.PROVEN || depth <= 0 || !(origin.root() instanceof Parameter parameter)
                || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)) {
            return local;
        }
        List<CallGraph.Call> callers = incoming.uniqueCallsTo(method);
        boolean all = !callers.isEmpty();
        boolean any = local == Validation.POSSIBLE;
        int index = method.getParameters().indexOf(parameter);
        for (CallGraph.Call caller : callers) {
            Origin outer = callerOrigin(caller.site(), index, origin);
            Validation validation = outer == null ? Validation.MISSING
                    : assess(parser, caller.site(), outer, visited, depth - 1);
            any |= validation != Validation.MISSING;
            all &= validation == Validation.PROVEN;
        }
        if (all && flow.callersKnown(method) && stability.preserved(origin, null, site)) {
            return Validation.PROVEN;
        }
        return any ? Validation.POSSIBLE : Validation.MISSING;
    }

    private Validation localCheck(String parser, MethodCallExpr site, Origin origin) {
        Validation result = Validation.MISSING;
        for (Check check : checks.getOrDefault(origin.root(), List.of())) {
            if (!check.parser().equals(parser) || !check.steps().equals(origin.steps())
                    || !Evidence.before(check.site(), site)) {
                continue;
            }
            boolean rejected = check.failure() == Failure.THROWN
                    || check.failure() == Failure.NON_EMPTY && NumericErrorResults.stopsOnErrors(check.site(), site);
            if (rejected && NumericGuardFlow.precedes(check.site(), site, check.direct())
                    && stability.preserved(origin, check.site(), site)) {
                return Validation.PROVEN;
            }
            result = Validation.POSSIBLE;
        }
        return result;
    }

    private Origin callerOrigin(MethodCallExpr call, int index, Origin origin) {
        if (index < 0 || index >= call.getArguments().size()) {
            return null;
        }
        Origin outer = source(call.getArgument(index), EXPRESSION_DEPTH);
        return outer == null ? null : outer.followedBy(origin);
    }

    private Origin source(Expression expression, int remaining) {
        if (remaining <= 0) {
            return null;
        }
        Expression value = Nodes.unwrap(expression);
        if (value instanceof CastExpr cast) {
            return extend(cast.getExpression(), "cast:" + cast.getTypeAsString(), remaining);
        }
        if (value instanceof ArrayAccessExpr access) {
            Long index = ConstantOperations.number(access.getIndex());
            return index == null ? null : extend(access.getName(), "index:" + index, remaining);
        }
        if (value instanceof MethodCallExpr call && call.getScope().isPresent()) {
            String step = step(call);
            return step == null ? null : extend(call.getScope().get(), step, remaining);
        }
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        if (declared == null || ConstantValues.isReassigned(declared)) {
            return null;
        }
        if (declared instanceof Parameter parameter && parameter.getParentNode().orElse(null) instanceof LambdaExpr lambda
                && lambda.getParentNode().orElse(null) instanceof MethodCallExpr loop
                && loop.getNameAsString().equals("forEach") && loop.getScope().isPresent()) {
            return extend(loop.getScope().get(), "element", remaining);
        }
        if (declared instanceof VariableDeclarator variable) {
            Expression initial = LocalTypes.stableLocal(value).flatMap(VariableDeclarator::getInitializer).orElse(null);
            if (initial == null) {
                return null;
            }
            Origin upstream = source(initial, remaining - 1);
            if (upstream == null) {
                return new Origin(variable, List.of());
            }
            if (initial instanceof MethodCallExpr split && split.getNameAsString().equals("split")
                    && !NumericReadStability.arrayOnlyRead(variable)) {
                return new Origin(upstream.root(), upstream.steps(), false);
            }
            return upstream;
        }
        return declared instanceof Parameter ? new Origin(declared, List.of()) : null;
    }

    private Origin extend(Expression receiver, String step, int remaining) {
        Origin origin = source(receiver, remaining - 1);
        return origin == null ? null : origin.append(step);
    }

    private String step(MethodCallExpr call) {
        if (PropertyAccess.readProperty(call).isPresent() || stability.recordAccessor(call)) {
            return call.getNameAsString();
        }
        if (!STRING_STEPS.contains(call.getNameAsString())) {
            return null;
        }
        List<String> arguments = new ArrayList<>();
        for (Expression expression : call.getArguments()) {
            String text = NumericText.literal(expression).orElse(null);
            if (text == null) {
                return null;
            }
            arguments.add(text.length() + ":" + text);
        }
        return call.getNameAsString() + arguments;
    }
}
