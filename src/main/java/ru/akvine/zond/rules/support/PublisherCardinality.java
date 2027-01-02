package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Set;

/** Верхняя граница числа входов в обработчик Flux за одну подписку. */
public final class PublisherCardinality {
    private static final String FLUX = "reactor.core.publisher.Flux";
    private static final Set<String> PRESERVING = Set.of("map", "filter", "takeWhile", "distinct", "skip",
            "delayElements", "delaySequence", "doOnNext", "doOnError", "doOnComplete", "publishOn", "subscribeOn",
            "limitRate", "hide", "name", "checkpoint", "cast", "ofType", "log");
    private static final Set<String> OPERATORS = Set.of("map", "filter", "flatMap", "flatMapSequential", "concatMap",
            "switchMap", "doOnNext", "takeWhile", "dropWhile");
    private static final Set<String> TERMINALS = Set.of("blockLast", "blockFirst", "subscribe", "block", "toFuture");
    private static final int DEPTH = 16;
    private static final long UNKNOWN = -1;

    private PublisherCardinality() {
    }

    public static long inputs(MethodCallExpr operation) {
        if (!OPERATORS.contains(operation.getNameAsString()) || operation.getScope().isEmpty()) {
            return UNKNOWN;
        }
        Expression current = Nodes.unwrap(operation.getScope().get());
        long limit = UNKNOWN;
        for (int step = 0; step < DEPTH; step++) {
            if (!(current instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
                return limit >= 0 && LibraryTypes.isType(current, FLUX) ? limit : UNKNOWN;
            }
            String name = call.getNameAsString();
            if (name.equals("take") && !call.getArguments().isEmpty()) {
                limit = minimum(limit, PageCardinality.ceiling(call.getArgument(0)));
            } else if (!PRESERVING.contains(name)) {
                if (!LibrarySymbols.qualified(call, FLUX)) {
                    return UNKNOWN;
                }
                return minimum(limit, factory(call));
            }
            current = Nodes.unwrap(call.getScope().orElseThrow());
        }
        return UNKNOWN;
    }

    public static long factory(MethodCallExpr call) {
        int arity = call.getArguments().size();
        return switch (call.getNameAsString()) {
            // В отличие от IntStream.range второе значение — количество элементов.
            case "range" -> arity == 2 ? PageCardinality.ceiling(call.getArgument(1)) : UNKNOWN;
            case "empty", "error", "never" -> 0;
            case "fromArray", "fromIterable" -> arity == 1 ? IterationBounds.upperBound(call.getArgument(0), DEPTH) : UNKNOWN;
            case "just" -> {
                if (arity != 1) {
                    yield arity;
                }
                Expression input = Nodes.unwrap(call.getArgument(0));
                if (input.isArrayCreationExpr() || LocalTypes.typeOf(input).map(type -> type.endsWith("[]")).orElse(true)) {
                    yield IterationBounds.upperBound(input, DEPTH);
                }
                yield 1;
            }
            default -> UNKNOWN;
        };
    }

    public static long minimum(long first, long second) {
        return first < 0 ? second : second < 0 ? first : Math.min(first, second);
    }

    /** Оставляем возможный повтор для retry, repeat, неизвестного продолжения или нескольких подписчиков. */
    public static boolean atMostOnce(MethodCallExpr operation) {
        long bound = inputs(operation);
        if (bound < 0 || bound > 1) {
            return false;
        }
        MethodCallExpr site = operation;
        for (int step = 0; step < DEPTH; step++) {
            site = StreamDemand.nextCall(site);
            if (site == null) {
                return false;
            }
            String name = site.getNameAsString();
            if (TERMINALS.contains(name)) {
                return true;
            }
            if (!PRESERVING.contains(name) && !OPERATORS.contains(name)
                    && !name.equals("collectList") && !name.equals("take") && !name.equals("then")) {
                return false;
            }
        }
        return false;
    }
}
