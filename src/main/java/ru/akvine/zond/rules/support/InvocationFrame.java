package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.ArrayList;
import java.util.List;

/** Контекст конкретного вызова. Аргументы и возвращённые выражения относятся к одной и той же цепочке вызовов. */
public record InvocationFrame(CallGraph graph, InvocationNumbers numbers, MethodDeclaration target,
                        MethodCallExpr invocation, InvocationFrame parent) {

    public record Value(Expression input, InvocationFrame frame) {
        public Value nested(Expression value) {
            return new Value(Nodes.unwrap(value), frame);
        }

        public List<Value> sources() {
            if (input.isCastExpr()) {
                return List.of(nested(input.asCastExpr().getExpression()));
            }
            if (input.isConditionalExpr()) {
                Expression thenValue = input.asConditionalExpr().getThenExpr();
                Expression elseValue = input.asConditionalExpr().getElseExpr();
                if (frame.numbers.value(input.asConditionalExpr().getCondition()) instanceof Boolean answer) {
                    return List.of(nested(answer ? thenValue : elseValue));
                }
                return List.of(nested(thenValue), nested(elseValue));
            }
            if (input instanceof MethodCallExpr call) {
                List<MethodDeclaration> targets = frame.graph.targetsOf(call);
                if (targets.size() != 1 || frame.target == targets.getFirst()) {
                    return List.of();
                }
                MethodDeclaration method = targets.getFirst();
                if (method.getParameters().size() != call.getArguments().size()) {
                    return List.of();
                }
                InvocationFrame child = frame.enter(call, method);
                List<Value> values = new ArrayList<>();
                for (Expression exit : InvocationFrame.returns(method)) {
                    if (child.numbers.reachable(exit)) {
                        values.add(new Value(exit, child));
                    }
                }
                return values;
            }
            if (!input.isNameExpr() && !input.isFieldAccessExpr()) {
                return List.of();
            }
            Node declared = LocalTypes.findDeclaration(input).orElse(null);
            if (declared instanceof Parameter parameter && frame.target != null && !ConstantValues.isReassigned(parameter)) {
                for (int i = 0; i < frame.target.getParameters().size(); i++) {
                    if (parameter == frame.target.getParameter(i) && !parameter.isVarArgs()) {
                        return List.of(frame.parent.at(frame.invocation.getArgument(i)));
                    }
                }
            }
            return frame.numbers.definitions(input).alternatives(input).stream().map(this::nested).toList();
        }
    }

    public static List<Expression> returns(MethodDeclaration target) {
        if (target.getBody().isEmpty()) {
            return List.of();
        }
        List<Expression> result = new ArrayList<>();
        for (ReturnStmt exit : target.getBody().get().findAll(ReturnStmt.class)) {
            if (!Nodes.isInNestedScope(exit, target) && !ConstantValues.isUnreachable(exit, null)) {
                exit.getExpression().map(Nodes::unwrap).ifPresent(result::add);
            }
        }
        return result;
    }

    public Value at(Expression input) {
        return new Value(Nodes.unwrap(input), this);
    }

    public InvocationFrame enter(MethodCallExpr site, MethodDeclaration method) {
        return new InvocationFrame(graph, numbers.enter(site, method), method, site, this);
    }

    public static InvocationFrame resolve(CallGraph graph, MethodCallExpr site, List<CallGraph.Invocation> route) {
        Node root = route.isEmpty() ? Nodes.invocationOwner(site).orElse(null) : route.getFirst().caller();
        InvocationNumbers numbers = new InvocationNumbers(graph, root);
        numbers.conditions();
        InvocationFrame frame = new InvocationFrame(graph, numbers, null, null, null);
        for (CallGraph.Invocation step : route) {
            if (!frame.numbers.reachable(step.site())) {
                return null;
            }
            frame = frame.enter(step.site(), step.target());
        }
        return frame.numbers.reachable(site) ? frame : null;
    }
}
