package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.privacy.ForwardedArguments.Hop;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Допустимые пути до чтения одного аргумента. Сами строки и результаты их подстановки не кешируются. */
public final class InputPaths implements Predicate<ArgumentFacts> {
    private static final int MAX_PATHS = 16;
    private List<List<Hop>> paths;

    public InputPaths(List<Hop> first) {
        if (!first.isEmpty()) {
            paths = new ArrayList<>();
            paths.add(List.copyOf(first));
        }
    }

    public void include(List<Hop> chain) {
        if (paths == null) {
            return;
        }
        if (chain.isEmpty() || paths.size() == MAX_PATHS) {
            paths = null;
        } else {
            paths.add(List.copyOf(chain));
        }
    }

    public boolean composed() {
        return paths != null && paths.getFirst().getLast().composed();
    }

    public List<List<Hop>> chains() {
        return paths == null ? List.of() : Collections.unmodifiableList(paths);
    }

    public boolean restricted() {
        return paths != null;
    }

    @Override
    public boolean test(ArgumentFacts choice) {
        return paths == null || paths.stream().anyMatch(path -> reachable(path, choice));
    }

    public static boolean reachable(List<Hop> hops, ArgumentFacts facts) {
        return reachable(hops, hops.size() - 1, facts, 2);
    }

    /** Если два параметра получены из одного флага, допускаются только два согласованных набора. */
    public static boolean reachable(List<Hop> hops, int index, ArgumentFacts facts, int remainingSplits) {
        if (index < 0) {
            return true;
        }
        Hop hop = hops.get(index);
        ArgumentFacts nested = facts.invoke(hop.arguments(), hop.target());
        List<Flag> linked = remainingSplits > 0 ? sharedFlag(hop, facts) : List.of();
        if (linked.isEmpty()) {
            return hop.reaches(nested) && reachable(hops, index - 1, nested, remainingSplits);
        }
        for (boolean selected : List.of(true, false)) {
            for (Flag flag : linked) {
                nested.bind(flag.parameter(), selected != flag.inverted());
            }
            if (hop.reaches(nested) && reachable(hops, index - 1, nested, remainingSplits - 1)) {
                return true;
            }
        }
        return false;
    }

    public record Flag(Parameter parameter, boolean inverted) {
    }

    public static List<Flag> sharedFlag(Hop hop, ArgumentFacts facts) {
        if (hop.arguments().size() < 2) {
            return List.of();
        }
        Map<Node, List<Flag>> groups = null;
        List<Flag> linked = List.of();
        int count = Math.min(hop.arguments().size(), hop.target().getParameters().size());
        for (int i = 0; i < count; i++) {
            Parameter parameter = hop.target().getParameter(i);
            String type = LocalTypes.typeName(parameter.getType());
            if (!type.equals("boolean") && !type.equals("Boolean")) {
                continue;
            }
            Expression value = Nodes.unwrap(hop.arguments().get(i));
            if (facts.condition(value).isPresent()) {
                continue;
            }
            boolean inverted = value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT;
            Expression subject = LocalTypes.aliasReference(inverted ? value.asUnaryExpr().getExpression() : value);
            Node declared = LocalTypes.findDeclaration(subject).orElse(null);
            if (subject.isNameExpr() && (declared instanceof Parameter && !ConstantValues.isReassigned(declared)
                    || LocalTypes.stableLocal(subject).isPresent())) {
                if (groups == null) {
                    groups = new IdentityHashMap<>();
                }
                List<Flag> flags = groups.computeIfAbsent(declared, ignored -> new ArrayList<>());
                flags.add(new Flag(parameter, inverted));
                if (flags.size() > 1 && linked.isEmpty()) {
                    linked = flags;
                }
            }
        }
        return linked;
    }
}
