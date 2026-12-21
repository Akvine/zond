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
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PropertyAccess;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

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
    private final Map<Node, List<Check>> checks = new IdentityHashMap<>();

    public NumericValidationPaths(List<SourceFile> files) {
        this.incoming = CallGraph.incoming(files);
    }

    public record Check(String parser, List<String> steps, MethodCallExpr site) {
    }

    public record Origin(Node root, List<String> steps) {
        public Origin append(String step) {
            List<String> updated = new ArrayList<>(steps);
            updated.add(step);
            return new Origin(root, updated);
        }

        public Origin followedBy(List<String> tail) {
            List<String> updated = new ArrayList<>(steps);
            updated.addAll(tail);
            return new Origin(root, updated);
        }
    }

    public void remember(MethodCallExpr parse) {
        walk(parse, (origin, site) -> {
            checks.computeIfAbsent(origin.root(), key -> new ArrayList<>())
                    .add(new Check(parse.getNameAsString(), origin.steps(), site));
            return false;
        });
    }

    public boolean validated(MethodCallExpr parse) {
        return !checks.isEmpty() && walk(parse, (origin, site) ->
                checks.getOrDefault(origin.root(), List.of()).stream().anyMatch(check ->
                        check.parser().equals(parse.getNameAsString()) && check.steps().equals(origin.steps())
                                && Evidence.before(check.site(), site)));
    }

    private boolean walk(MethodCallExpr parse, BiPredicate<Origin, MethodCallExpr> visit) {
        if (parse.getArguments().size() != 1) {
            return false;
        }
        Origin origin = source(parse.getArgument(0), EXPRESSION_DEPTH);
        return origin != null && previous(parse, origin, visit, new IdentityHashMap<>(), CALL_DEPTH);
    }

    private boolean previous(MethodCallExpr site, Origin origin, BiPredicate<Origin, MethodCallExpr> visit,
                             Map<MethodCallExpr, Boolean> visited, int remaining) {
        if (visited.size() >= MAX_SITES || visited.put(site, Boolean.TRUE) != null) {
            return false;
        }
        if (visit.test(origin, site)) {
            return true;
        }
        if (remaining <= 0 || !(origin.root() instanceof Parameter parameter)
                || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)) {
            return false;
        }
        int index = method.getParameters().indexOf(parameter);
        for (CallGraph.Call caller : incoming.uniqueCallsTo(method)) {
            if (index >= 0 && index < caller.site().getArguments().size()) {
                Origin outer = source(caller.site().getArgument(index), EXPRESSION_DEPTH);
                if (outer != null && previous(caller.site(), outer.followedBy(origin.steps()), visit, visited, remaining - 1)) {
                    return true;
                }
            }
        }
        return false;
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
            return upstream == null ? new Origin(variable, List.of()) : upstream;
        }
        return declared instanceof Parameter ? new Origin(declared, List.of()) : null;
    }

    private Origin extend(Expression receiver, String step, int remaining) {
        Origin origin = source(receiver, remaining - 1);
        return origin == null ? null : origin.append(step);
    }

    private String step(MethodCallExpr call) {
        if (PropertyAccess.readProperty(call).isPresent()) {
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
