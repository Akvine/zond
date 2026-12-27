package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.NullInputs;

import java.util.List;

import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.NULL_COLLECTOR_INPUT;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.NULL_IMMUTABLE_INPUT;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.NULL_OPTIONAL_INPUT;

/** Проверяет фактические элементы перед передачей в API, которое не принимает null. */
public final class FlowNullInputs {
    private FlowNullInputs() {
    }

    public record Problem(FlowAnalysis.Kind kind, Node site, String message, Confidence confidence, Node origin) {
    }

    public static Problem check(MethodCallExpr call, Sequence receiver, List<FlowValue> args, Sequence input) {
        String method = call.getNameAsString();
        if (args.isEmpty()) {
            return null;
        }
        if (method.equals("collect") && receiver != null && receiver.stream() && !receiver.values().isEmpty()
                && call.getArgument(0) instanceof MethodCallExpr collector && NullInputs.collector(collector)) {
            return collect(collector, receiver);
        }
        if (method.equals("copyOf") && input != null && (input.collection() || input.kind() == Sequence.Kind.MAP)
                && NullInputs.immutableFactory(call)) {
            if (input.kind() == Sequence.Kind.MAP && input.keys().contains("null")) {
                return new Problem(NULL_IMMUTABLE_INPUT, call, "Map.copyOf() выбросит NullPointerException. "
                        + "Карта содержит ключ null", Confidence.CONFIRMED, call.getArgument(0));
            }
            FlowValue value = rejected(input.values());
            if (value != null) {
                return problem(NULL_IMMUTABLE_INPUT, call, value, "copyOf() не допускает null в исходной коллекции");
            }
        }
        FlowValue candidate = rejected(args);
        if (candidate == null) {
            return null;
        }
        if (method.equals("of") && args.size() == 1 && LibrarySymbols.on(call, "java.util.Optional")) {
            return problem(NULL_OPTIONAL_INPUT, call, candidate,
                    "Optional.of() не принимает null. Если отсутствие значения допустимо, используйте ofNullable()");
        }
        if (NullInputs.immutableFactory(call)) {
            return problem(NULL_IMMUTABLE_INPUT, call, candidate, "Фабрика " + method + "() не принимает null");
        }
        if (args.getFirst().isNullish() && NullInputs.lookup(call)
                && NullInputs.immutableSource(call.getScope().orElseThrow()) != null) {
            return problem(NULL_IMMUTABLE_INPUT, call, args.getFirst(),
                    "Неизменяемая коллекция JDK не допускает null при вызове " + method + "()");
        }
        return null;
    }

    private static Problem collect(MethodCallExpr collector, Sequence source) {
        String name = collector.getNameAsString();
        if (name.equals("toUnmodifiableSet") || name.equals("toUnmodifiableList")) {
            FlowValue item = rejected(source.values());
            return item == null ? null : problem(NULL_COLLECTOR_INPUT, collector, item,
                    "Collectors." + name + "() не допускает элементы null");
        }
        if (collector.getArguments().isEmpty()) {
            return null;
        }
        boolean group = name.equals("groupingBy") || name.equals("groupingByConcurrent");
        // При явном поставщике карты допустимость null-ключа зависит от конкретной реализации.
        boolean rejectsKey = group || name.equals("toUnmodifiableMap")
                || name.equals("toConcurrentMap") && collector.getArguments().size() < 4;
        if (rejectsKey) {
            Problem key = mapping(collector, source, 0, "ключ");
            if (key != null) {
                return key;
            }
        }
        return !group && collector.getArguments().size() >= 2 ? mapping(collector, source, 1, "значение") : null;
    }

    private static Problem mapping(MethodCallExpr collector, Sequence source, int index, String role) {
        Expression function = Nodes.unwrap(collector.getArgument(index));
        FlowValue item;
        if (function instanceof LambdaExpr lambda && lambda.getParameters().size() == 1
                && lambda.getExpressionBody().isPresent()) {
            Expression body = Nodes.unwrap(lambda.getExpressionBody().orElseThrow());
            while (body.isCastExpr()) {
                body = Nodes.unwrap(body.asCastExpr().getExpression());
            }
            if (body.isNullLiteralExpr()) {
                item = FlowValue.nullValue("результат функции", body);
            } else if (body.isNameExpr() && body.asNameExpr().getNameAsString()
                    .equals(lambda.getParameter(0).getNameAsString())) {
                item = rejected(source.values());
            } else {
                return null;
            }
        } else if (function instanceof MethodCallExpr factory && factory.getNameAsString().equals("identity")
                && LibrarySymbols.on(factory, "java.util.function.Function")) {
            item = rejected(source.values());
        } else {
            return null;
        }
        return item == null ? null : problem(NULL_COLLECTOR_INPUT, function, item,
                "Collectors." + collector.getNameAsString() + "() не допускает " + role + " null");
    }

    private static FlowValue rejected(List<FlowValue> values) {
        FlowValue possible = null;
        for (FlowValue value : values) {
            if (value.isNull()) {
                return value;
            }
            if (value.isNullish()) {
                possible = value;
            }
        }
        return possible;
    }

    private static Problem problem(FlowAnalysis.Kind kind, Node site, FlowValue value, String description) {
        String detail = value.isNull() ? ". Здесь передан null, возникнет NullPointerException"
                : ". На одном из путей возможен null и NullPointerException";
        Confidence confidence = value.isNull() ? Confidence.CONFIRMED : Confidence.PROBABLE;
        return new Problem(kind, site, description + detail, confidence, value.origin());
    }
}
