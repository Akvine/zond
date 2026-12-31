package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.IterationUse;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** От выражения смещения к обновляемой переменной в цикле, в том числе у вызывающей стороны DAO. */
public final class OffsetProgress {
    private static final int MAX_STEPS = 96;
    private static final int MAX_DEPTH = 16;
    private final Map<Node, OffsetCounters> counters = new IdentityHashMap<>();
    private final Map<Node, LocalDefinitions> definitions = new IdentityHashMap<>();
    private final CallGraph.Invocations entries;

    public OffsetProgress(List<SourceFile> sources) {
        this.entries = CallGraph.invocations(sources);
    }

    public record Evidence(Node loop, Expression number, List<MethodCallExpr> calls, Expression execution) {
    }

    public Evidence evidence(PageOffset offset) {
        return evidence(offset, Map.of());
    }

    public Evidence evidence(PageOffset offset, Map<Node, Expression> arguments) {
        Search search = new Search(arguments);
        if (offset.value() == null || !search.moving(offset.value(), offset.execution(), offset.next(), 0)) {
            return null;
        }
        return new Evidence(search.loop, search.number, List.copyOf(search.calls), offset.execution());
    }

    public Node changes(Node variable, Expression reference, Expression site, boolean pageObject) {
        Node loop = Loops.enclosingIteration(site).orElse(null);
        while (loop != null) {
            if (Nodes.isInside(reference, loop) && !IterationBounds.isSmallIteration(loop)
                    && !IterationUse.small(site) && !Loops.endsIteration(site)
                    && counters.computeIfAbsent(loop, OffsetCounters::new).moves(variable, pageObject)) {
                return loop;
            }
            loop = Loops.enclosingIteration(loop).orElse(null);
        }
        return null;
    }

    public final class Search {
        private final Map<Node, Expression> arguments;
        private final List<MethodCallExpr> calls = new ArrayList<>();
        private int remaining = MAX_STEPS;
        private Node loop;
        private Expression number;

        public Search(Map<Node, Expression> arguments) {
            this.arguments = arguments;
        }

        public boolean moving(Expression input, Expression site, boolean pageObject, int depth) {
            if (--remaining < 0 || depth >= MAX_DEPTH) {
                return false;
            }
            Expression value = Nodes.unwrap(input);
            if (value.isCastExpr()) {
                return moving(value.asCastExpr().getExpression(), site, pageObject, depth + 1);
            }
            if (value instanceof UnaryExpr unary) {
                return (OffsetCounters.change(unary) || unary.getOperator() == UnaryExpr.Operator.MINUS
                        || unary.getOperator() == UnaryExpr.Operator.PLUS)
                        && moving(unary.getExpression(), site, pageObject, depth + 1);
            }
            if (value instanceof BinaryExpr binary) {
                return arithmetic(binary, site, depth + 1);
            }
            if (value instanceof MethodCallExpr call) {
                return calculated(call, site, depth + 1);
            }
            if (value.isConditionalExpr()) {
                return moving(value.asConditionalExpr().getThenExpr(), site, pageObject, depth + 1)
                        || moving(value.asConditionalExpr().getElseExpr(), site, pageObject, depth + 1);
            }
            Node variable = LocalTypes.findDeclaration(value).orElse(null);
            if (variable == null) {
                return false;
            }
            loop = changes(variable, value, site, pageObject);
            if (loop != null) {
                number = counters.get(loop).update(variable, value);
                return true;
            }
            if (variable instanceof Parameter parameter && !ConstantValues.isReassigned(parameter)
                    && parameter.getParentNode().orElse(null) instanceof MethodDeclaration method) {
                return supplied(method, parameter, site, pageObject, depth + 1);
            }
            Node scope = Nodes.enclosingCallable(value).orElse(null);
            if (scope == null) {
                return false;
            }
            Expression source = definitions.computeIfAbsent(scope, LocalDefinitions::new).source(value);
            return source != value && moving(source, site, pageObject, depth + 1);
        }

        public boolean supplied(MethodDeclaration method, Parameter parameter, Expression site, boolean pageObject, int depth) {
            if (!arguments.isEmpty()) {
                Expression argument = arguments.get(parameter);
                return argument != null && moving(argument, site, pageObject, depth);
            }
            int index = method.getParameters().indexOf(parameter);
            if (index < 0 || parameter.isVarArgs()) {
                return false;
            }
            for (CallGraph.Invocation entry : entries.uniqueCallsTo(method)) {
                if (--remaining < 0) {
                    return false;
                }
                MethodCallExpr caller = entry.site();
                if (entry.caller() != method && caller.getArguments().size() > index && RepeatedExecutions.active(caller)
                        && new ArgumentFacts().invoke(caller, method).reachable(site, method)
                        && moving(caller.getArgument(index), caller, pageObject, depth)) {
                    calls.add(caller);
                    return true;
                }
            }
            return false;
        }

        public boolean arithmetic(BinaryExpr binary, Expression site, int depth) {
            Expression left = binary.getLeft();
            Expression right = binary.getRight();
            return switch (binary.getOperator()) {
                case MINUS, PLUS -> !(binary.getOperator() == BinaryExpr.Operator.MINUS && left.equals(right))
                        && (moving(left, site, false, depth) || moving(right, site, false, depth));
                case MULTIPLY -> ValueOrigins.number(left) != 0 && ValueOrigins.number(right) != 0
                        && (moving(left, site, false, depth) || moving(right, site, false, depth));
                case DIVIDE -> !left.equals(right) && moving(left, site, false, depth);
                default -> false;
            };
        }

        public boolean calculated(MethodCallExpr call, Expression site, int depth) {
            String name = call.getNameAsString();
            if (call.getArguments().isEmpty() && call.getScope().isPresent()
                    && (name.equals("getOffset") || name.equals("getPageNumber"))) {
                Expression receiver = call.getScope().get();
                Expression origin = LocalTypes.initialExpression(receiver);
                PageOffset offset = origin instanceof MethodCallExpr factory ? PageOffset.of(factory) : null;
                return offset != null ? moving(offset.value(), site, offset.next(), depth)
                        : moving(receiver, site, true, depth);
            }
            if (!JavaApiTypes.isMath(call)) {
                return false;
            }
            if (name.equals("toIntExact") && call.getArguments().size() == 1) {
                return moving(call.getArgument(0), site, false, depth);
            }
            if (call.getArguments().size() != 2) {
                return false;
            }
            Expression left = call.getArgument(0);
            Expression right = call.getArgument(1);
            return switch (name) {
                case "addExact", "subtractExact", "max" -> moving(left, site, false, depth)
                        || moving(right, site, false, depth);
                case "multiplyExact" -> ValueOrigins.number(left) != 0 && ValueOrigins.number(right) != 0
                        && (moving(left, site, false, depth) || moving(right, site, false, depth));
                default -> false;
            };
        }
    }
}
