package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.flow.HttpBodyProjection.Kind;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Map;

import static ru.akvine.zond.rules.flow.HttpBodyFactories.PROPERTY;

/** Связывает hasBody(), чтение тела и локальные копии с конкретным экземпляром HttpEntity. */
public final class HttpBodyReads {
    private static final String GETTER = ".getBody()";

    private final ExpressionValues<Expression, Map<String, FlowValue>> constructed;

    public HttpBodyReads(ExpressionValues<Expression, Map<String, FlowValue>> constructed) {
        this.constructed = constructed;
    }

    public FlowValue evaluate(MethodCallExpr call, List<FlowValue> arguments, FlowState state) {
        String method = call.getNameAsString();
        if (!method.equals("hasBody") && !method.equals("getBody")) {
            FlowValue value = HttpBodyFactories.create(call, arguments);
            if (value == null) {
                return null;
            }
            constructed.put(call, Map.of(PROPERTY, value));
            return FlowValue.notNull("создан HTTP-ответ", call);
        }
        if (!arguments.isEmpty() || call.getScope().isEmpty()) {
            return null;
        }
        Expression scope = Nodes.unwrap(call.getScope().orElseThrow());
        FlowValue value = body(scope, state);
        if (value == null) {
            return null;
        }
        if (method.equals("hasBody")) {
            if (value.isNull() || value.isNotNull()) {
                int flag = value.isNotNull() ? 1 : 0;
                return FlowValue.number(flag, flag).withReason(value.reason(), call);
            }
            return FlowValue.bool();
        }
        return value.isNull() || value.isNotNull() ? value
                : FlowValue.maybeNull("Spring допускает HTTP-сообщение без тела", call);
    }

    public FlowValue body(Expression scope, FlowState state) {
        String owner = FlowInterpreter.key(scope, state);
        if (owner == null) {
            Map<String, FlowValue> fields = constructed.get(scope);
            return fields == null ? null : fields.get(PROPERTY);
        }
        FlowValue stored = state.heap.property(owner, PROPERTY);
        if (stored == null && LibraryTypes.declared(scope).filter(HttpBodyFactories::supported).isEmpty()) {
            return null;
        }
        if (state.hasFacts()) {
            for (String alias : state.heap.aliases(owner, true)) {
                FlowValue guard = state.fact(alias + GETTER);
                if (guard != null && (guard.isNotNull() || guard.isNull())) {
                    return guard;
                }
                FlowValue copy = state.readCopy(alias + GETTER);
                if (copy != null && (copy.isNotNull() || copy.isNull())) {
                    return copy;
                }
            }
        }
        return stored == null ? FlowValue.unknown() : stored;
    }

    public void remember(String variable, Expression source, FlowState state) {
        Expression expression = source;
        boolean positive = true;
        while (expression instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            expression = Nodes.unwrap(unary.getExpression());
            positive = !positive;
        }
        if (expression instanceof NameExpr name && HttpBodyProjection.active(state)) {
            for (Kind kind : Kind.values()) {
                new HttpBodyProjection(name.getNameAsString(), kind).copy(variable, positive, state);
            }
            return;
        }
        if (!(expression instanceof MethodCallExpr call)) {
            return;
        }
        if (optional(call)) {
            link(variable, Kind.OPTIONAL, call.getArgument(0), true, state);
        } else if (call.getNameAsString().equals("hasBody")) {
            link(variable, Kind.FLAG, call, positive, state);
        } else if (call.getNameAsString().equals("getBody")) {
            link(variable, Kind.BODY, call, true, state);
        }
    }

    public void link(String variable, Kind kind, Expression input, boolean positive, FlowState state) {
        Expression value = Nodes.unwrap(input);
        if (value instanceof NameExpr name && kind == Kind.OPTIONAL && HttpBodyProjection.active(state)) {
            HttpBodyProjection source = new HttpBodyProjection(name.getNameAsString(), Kind.BODY);
            if (source.present(state)) {
                for (String owner : state.names()) {
                    FlowValue link = state.fact(source.link(owner));
                    if (link != null) {
                        new HttpBodyProjection(variable, kind).connect(owner, true, link.origin(), state);
                    }
                }
            }
            return;
        }
        String owner = receiver(value, kind == Kind.FLAG ? "hasBody" : "getBody", state);
        if (owner == null || owner.equals(variable)) {
            return;
        }
        HttpBodyProjection projection = new HttpBodyProjection(variable, kind);
        for (String alias : state.heap.aliases(owner, true)) {
            projection.connect(alias, positive, value, state);
        }
        if (kind == Kind.BODY) {
            state.rememberReadCopy(owner + GETTER, variable);
        }
    }

    public String receiver(Expression value, String getter, FlowState state) {
        if (!(value instanceof MethodCallExpr call) || !call.getNameAsString().equals(getter)
                || !call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return null;
        }
        Expression scope = Nodes.unwrap(call.getScope().orElseThrow());
        return body(scope, state) == null ? null : FlowInterpreter.key(scope, state);
    }

    public static boolean optional(MethodCallExpr call) {
        return call.getNameAsString().equals("ofNullable") && call.getArguments().size() == 1
                && LibrarySymbols.qualified(call, "java.util.Optional");
    }

    public void refine(Expression condition, boolean truth, FlowState state) {
        boolean linked = HttpBodyProjection.active(state);
        if (condition instanceof NameExpr name && linked) {
            new HttpBodyProjection(name.getNameAsString(), Kind.FLAG).refine(truth, condition, state);
            return;
        }
        if (condition instanceof BinaryExpr binary && linked) {
            if (binary.getOperator() != BinaryExpr.Operator.NOT_EQUALS
                    && binary.getOperator() != BinaryExpr.Operator.EQUALS) {
                return;
            }
            boolean present = binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS == truth;
            if (binary.getRight().isNullLiteralExpr()) {
                checkValue(binary.getLeft(), present, condition, state);
            } else if (binary.getLeft().isNullLiteralExpr()) {
                checkValue(binary.getRight(), present, condition, state);
            }
            return;
        }
        if (!(condition instanceof MethodCallExpr call)) {
            return;
        }
        String method = call.getNameAsString();
        if (method.equals("hasBody")) {
            String owner = receiver(call, "hasBody", state);
            if (owner != null) {
                HttpBodyProjection.refineOwner(owner, truth, call, state);
            }
        } else if ((method.equals("isPresent") || method.equals("isEmpty"))
                && call.getArguments().isEmpty() && call.getScope().isPresent()) {
            Expression tested = Nodes.unwrap(call.getScope().orElseThrow());
            boolean present = method.equals("isPresent") == truth;
            if (tested instanceof MethodCallExpr factory && optional(factory)) {
                checkValue(factory.getArgument(0), present, call, state);
            } else if (tested instanceof NameExpr local && linked) {
                new HttpBodyProjection(local.getNameAsString(), Kind.OPTIONAL).refine(present, call, state);
            }
        } else if (linked && (method.equals("nonNull") || method.equals("isNull"))
                && call.getArguments().size() == 1 && LibrarySymbols.on(call, "java.util.Objects")) {
            checkValue(call.getArgument(0), method.equals("nonNull") == truth, call, state);
        }
    }

    public void checkValue(Expression input, boolean present, Expression guard, FlowState state) {
        Expression value = Nodes.unwrap(input);
        if (value instanceof NameExpr name) {
            new HttpBodyProjection(name.getNameAsString(), Kind.BODY).refine(present, guard, state);
            return;
        }
        String owner = receiver(value, "getBody", state);
        if (owner != null) {
            HttpBodyProjection.refineOwner(owner, present, guard, state);
        }
    }
}
