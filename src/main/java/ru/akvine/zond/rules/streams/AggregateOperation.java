package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.StreamTraversal;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TraversalSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Описание одного агрегата. Отбор элемента и ограничение длины требуют разных условий объединения. */
public record AggregateOperation(MethodCallExpr site, String kind, Expression input, List<String> selection,
                                 boolean sizeOnly) {
    private static final Set<String> TERMINALS = Set.of("min", "max", "count", "sum", "average", "summaryStatistics");
    private static final Set<String> SHAPING = Set.of("filter", "distinct", "limit", "skip", "takeWhile", "dropWhile");
    private static final Set<String> OPERATORS = Set.of("sum", "min", "max");
    private static final Map<String, String> COLLECTORS = Map.ofEntries(
            Map.entry("counting", "count"), Map.entry("minBy", "min"), Map.entry("maxBy", "max"),
            Map.entry("summingInt", "sum"), Map.entry("summingLong", "sum"), Map.entry("summingDouble", "sum"),
            Map.entry("averagingInt", "average"), Map.entry("averagingLong", "average"),
            Map.entry("averagingDouble", "average"), Map.entry("summarizingInt", "summaryStatistics"),
            Map.entry("summarizingLong", "summaryStatistics"), Map.entry("summarizingDouble", "summaryStatistics"));

    public static AggregateOperation find(MethodCallExpr call, List<SourceFile> sources, int targetJava) {
        String name = call.getNameAsString();
        if (!TERMINALS.contains(name) && !name.equals("collect") && !name.equals("reduce")) {
            return null;
        }
        if ((name.equals("min") || name.equals("max")) && !call.getArguments().isEmpty()
                && LibrarySymbols.on(call, "java.util.Collections")) {
            Expression input = call.getArgument(0);
            return call.getArguments().size() <= 2 && ActiveInvocations.active(call)
                    && !IterationBounds.isSmallSource(input) && !GuardedSize.smallSource(input, call)
                    && (call.getArguments().size() == 1 || new OrderCallbacks(sources).safe(call.getArgument(1)))
                    ? new AggregateOperation(call, name, input, List.of(), false) : null;
        }
        MethodCallExpr step = call.getScope().map(LocalTypes::initialExpression)
                .filter(MethodCallExpr.class::isInstance).map(MethodCallExpr.class::cast).orElse(null);
        if (step == null || !TraversalSource.stage(step.getNameAsString()) && !source(step)) {
            return null;
        }
        OrderCallbacks callbacks = new OrderCallbacks(sources);
        String kind = terminal(call, callbacks);
        if (kind == null || !ActiveInvocations.active(call)) {
            return null;
        }
        List<String> selection = new ArrayList<>();
        boolean shaping = false;
        for (int depth = 0; depth < 32; depth++) {
            if (source(step)) {
                Expression input = step.getArguments().isEmpty() ? step.getScope().orElse(null) : step.getArgument(0);
                if (input == null || !StreamReceivers.jdk(call, sources)
                        || IterationBounds.isSmallSource(input) || GuardedSize.smallSource(input, call)) {
                    return null;
                }
                boolean skipped = StreamTraversal.isBounded(step, targetJava, null);
                if (skipped && !name.equals("count")) {
                    return null;
                }
                return new AggregateOperation(call, kind, input, List.copyOf(selection), skipped);
            }
            String stage = step.getNameAsString();
            if (!TraversalSource.stage(stage) || step.getScope().isEmpty() || stage.equals("peek")
                    || stage.startsWith("mapMulti")) {
                return null;
            }
            if (!step.getArguments().isEmpty() && !stage.equals("limit") && !stage.equals("skip")
                    && !callbacks.safe(step.getArgument(0))) {
                return null;
            }
            shaping |= SHAPING.contains(stage) || stage.startsWith("flatMap");
            if (shaping && !stage.equals("parallel") && !stage.equals("sequential")) {
                selection.add(step.getArguments().isEmpty() ? stage : stage + ":" + signature(step.getArgument(0)));
            }
            Expression previous = LocalTypes.initialExpression(step.getScope().get());
            if (!(previous instanceof MethodCallExpr link)) {
                return null;
            }
            step = link;
        }
        return null;
    }

    /** Фильтр оставляет полный обход входа. Для skip, limit и преобразований перед фильтром важен порядок. */
    public boolean fullInput() {
        return selection.stream().allMatch(stage -> stage.startsWith("filter:"));
    }

    public static boolean source(MethodCallExpr step) {
        String name = step.getNameAsString();
        if (name.equals("of") && step.getArguments().size() == 1) {
            Expression input = step.getArgument(0);
            if (LibrarySymbols.on(step, "java.util.stream.Stream")) {
                return AggregateInput.referenceArray(input);
            }
            return LibraryTypes.declared(input).filter(type -> type.isArrayType()).isPresent()
                    && (LibrarySymbols.on(step, "java.util.stream.IntStream")
                    || LibrarySymbols.on(step, "java.util.stream.LongStream")
                    || LibrarySymbols.on(step, "java.util.stream.DoubleStream"));
        }
        return step.getArguments().isEmpty() && (name.equals("stream") || name.equals("parallelStream"))
                || name.equals("stream") && step.getArguments().size() == 1 && LibrarySymbols.on(step, "java.util.Arrays");
    }

    public static String terminal(MethodCallExpr call, OrderCallbacks callbacks) {
        String name = call.getNameAsString();
        if (TERMINALS.contains(name)) {
            return call.getArguments().isEmpty() || call.getArguments().size() == 1 && callbacks.safe(call.getArgument(0))
                    ? name : null;
        }
        if (name.equals("reduce")) {
            return operator(call);
        }
        if (call.getArguments().size() != 1
                || !(LocalTypes.initialExpression(call.getArgument(0)) instanceof MethodCallExpr collector)
                || !LibrarySymbols.on(collector, "java.util.stream.Collectors")) {
            return null;
        }
        if (collector.getNameAsString().equals("reducing")) {
            return collector.getArguments().size() == 3 && !callbacks.safe(collector.getArgument(1))
                    ? null : operator(collector);
        }
        if (!collector.getArguments().isEmpty() && !callbacks.safe(collector.getArgument(0))) {
            return null;
        }
        return COLLECTORS.get(collector.getNameAsString());
    }

    public static String operator(MethodCallExpr reduction) {
        int count = reduction.getArguments().size();
        if (count < 1 || count > 3 || !(reduction.getArgument(count - 1) instanceof MethodReferenceExpr reference)
                || !OPERATORS.contains(reference.getIdentifier())) {
            return null;
        }
        return switch (Nodes.text(reference.getScope())) {
            case "Long", "Integer", "Double", "Math", "Float", "StrictMath" -> reference.getIdentifier();
            default -> null;
        };
    }

    /** Имена параметров лямбды не меняют условие. Ключ используется только внутри анализа. */
    public static String signature(Expression argument) {
        Expression input = LocalTypes.initialExpression(argument);
        if (input instanceof LambdaExpr lambda && lambda.getParameters().size() == 1 && lambda.getExpressionBody().isPresent()) {
            Expression body = lambda.getExpressionBody().orElseThrow().clone();
            String binding = lambda.getParameter(0).getNameAsString();
            for (NameExpr use : body.findAll(NameExpr.class)) {
                if (use.getNameAsString().equals(binding)) {
                    use.setName("$element");
                }
            }
            return body.toString();
        }
        return input.toString();
    }
}
