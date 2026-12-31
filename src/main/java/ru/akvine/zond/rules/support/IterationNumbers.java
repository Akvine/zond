package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;

import java.util.ArrayList;
import java.util.List;

/** Последовательность известных целых чисел. У большого диапазона учитываем только крайние значения. */
public record IterationNumbers(long first, long last, List<Long> values) {
    private static final int MAX_VALUES = 64;

    public IterationNumbers {
        values = List.copyOf(values);
    }

    public static IterationNumbers of(ForEachStmt loop) {
        VariableDeclarator element = loop.getVariableDeclarator();
        String type = element.getTypeAsString();
        if (!type.equals("int") && !type.equals("long") || ConstantValues.isReassigned(element)) {
            return null;
        }
        Expression current = LocalTypes.initialExpression(loop.getIterable());
        boolean reverse = false;
        for (int step = 0; step < 8 && current instanceof MethodCallExpr call; step++) {
            if (call.getNameAsString().equals("reversed") && call.getArguments().isEmpty() && call.getScope().isPresent()) {
                current = LocalTypes.initialExpression(call.getScope().get());
                reverse = !reverse;
                continue;
            }
            IterationNumbers input = source(call);
            return input == null || !reverse ? input : new IterationNumbers(input.last, input.first, input.values.reversed());
        }
        return null;
    }

    public static IterationNumbers source(MethodCallExpr call) {
        if (call.getNameAsString().equals("of") && LibrarySymbols.on(call, "java.util.List")) {
            return explicit(call);
        }
        if (!call.getNameAsString().equals("toList") || !call.getArguments().isEmpty()
                || !(call.getScope().orElse(null) instanceof MethodCallExpr stage)) {
            return null;
        }
        if (stage.getNameAsString().equals("boxed") && stage.getArguments().isEmpty()
                && stage.getScope().orElse(null) instanceof MethodCallExpr primitive) {
            stage = primitive;
        }
        boolean numeric = LibrarySymbols.on(stage, "java.util.stream.IntStream")
                || LibrarySymbols.on(stage, "java.util.stream.LongStream");
        if (stage.getNameAsString().equals("of") && (numeric || LibrarySymbols.on(stage, "java.util.stream.Stream"))) {
            return explicit(stage);
        }
        if (!numeric || !Evidence.named(stage, "range", "rangeClosed") || stage.getArguments().size() != 2) {
            return null;
        }
        Long start = IterationValues.number(stage.getArgument(0));
        Long end = IterationValues.number(stage.getArgument(1));
        boolean open = stage.getNameAsString().equals("range");
        if (start == null || end == null || end < start || open && end.equals(start)) {
            return null;
        }
        long last = open ? end - 1 : end;
        long width = last - start;
        if (width < 0 || width >= MAX_VALUES) {
            return new IterationNumbers(start, last, List.of());
        }
        List<Long> values = new ArrayList<>((int) width + 1);
        for (int offset = 0; offset <= width; offset++) {
            values.add(start + offset);
        }
        return new IterationNumbers(start, last, values);
    }

    public static IterationNumbers explicit(MethodCallExpr factory) {
        int count = factory.getArguments().size();
        if (count == 0 || count > MAX_VALUES) {
            return null;
        }
        List<Long> values = new ArrayList<>(count);
        for (Expression argument : factory.getArguments()) {
            Long number = IterationValues.number(argument);
            if (number == null) {
                return null;
            }
            values.add(number);
        }
        return new IterationNumbers(values.getFirst(), values.getLast(), values);
    }

    /** Считаем позиции, а не разные значения. Неразрешённая ветка может сработать для каждого элемента. */
    public boolean atMostOnce(ForEachStmt loop, Node site) {
        if (values.isEmpty()) {
            return false;
        }
        ArgumentFacts facts = new ArgumentFacts();
        int visits = 0;
        for (long value : values) {
            facts.assumeValue(loop.getVariableDeclarator(), value);
            boolean excluded = Guards.guardedByBranch(site, (test, expected) -> Nodes.isInside(test, loop.getBody())
                    && facts.condition(test).filter(matches -> !matches.equals(expected)).isPresent());
            if (excluded) {
                continue;
            }
            visits++;
            if (visits > 1) {
                return false;
            }
        }
        return true;
    }
}
