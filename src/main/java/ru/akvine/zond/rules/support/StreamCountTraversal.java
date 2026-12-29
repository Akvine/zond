package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Set;

/** Может ли размер источника заменить обход при count(). Не относится к изменяющим число элементов стадиям. */
public final class StreamCountTraversal {
    private static final Set<String> SIZED = Set.of("map", "mapToObj", "mapToInt", "mapToDouble", "mapToLong",
            "boxed", "asDoubleStream", "asLongStream", "sorted", "limit", "skip", "sequential", "parallel",
            "unordered", "peek", "onClose");
    private static final Set<String> SOURCES = Set.of("of", "ofNullable", "range", "rangeClosed", "stream", "parallelStream");

    private StreamCountTraversal() {
    }

    public static boolean preserves(String method) {
        return SIZED.contains(method);
    }

    public static boolean keepsSize(MethodCallExpr call) {
        for (MethodCallExpr step : StreamChains.callsBefore(call)) {
            if (SOURCES.contains(step.getNameAsString())) {
                return true;
            }
            if (!SIZED.contains(step.getNameAsString())) {
                return false;
            }
        }
        return false;
    }

    public static boolean countedBySize(MethodCallExpr operation) {
        if (!preserves(operation.getNameAsString()) || !keepsSize(operation)) {
            return false;
        }
        for (MethodCallExpr next : StreamChains.callsAfter(operation)) {
            String name = next.getNameAsString();
            if (name.equals("count")) {
                return next.getArguments().isEmpty();
            }
            if (!preserves(name) || name.equals("parallel") || name.equals("sorted")) {
                return false;
            }
        }
        return false;
    }
}
