package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.Set;

/** Выбор по позиции из кучи. Простой обход, копирование и агрегирование порядок не требуют. */
public final class HeapOrder {
    private static final Set<String> STAGES = Set.of("map", "mapToInt", "mapToLong", "mapToDouble",
            "filter", "peek", "boxed", "parallel", "sequential", "distinct");
    private static final String MESSAGE = "У кучи гарантирован приоритет головы. Позиции при обходе "
            + "не задают ранги. Для выборки по приоритету сортируйте до ограничения или извлекайте из копии через poll()";

    private HeapOrder() {
    }

    public static void inspect(Review scan) {
        scan.calls("limit", "skip").filter(HeapOrder::rank).forEach(call -> scan.report(call, MESSAGE));
        scan.calls("get").filter(get -> get.getArguments().size() == 1 && get.getScope().isPresent()
                && positive(get.getArgument(0)) && copy(get.getScope().get(), get))
                .forEach(call -> scan.report(call, MESSAGE));
        for (SourceFile source : scan.context().sources()) {
            for (ArrayAccessExpr read : source.nodesOf(ArrayAccessExpr.class)) {
                if (positive(read.getIndex()) && LocalTypes.initialExpression(read.getName()) instanceof MethodCallExpr array
                        && array.getNameAsString().equals("toArray") && array.getScope().filter(HeapOrder::heap).isPresent()
                        && (Nodes.unwrap(read.getName()) == array || SearchInput.unchanged(read.getName(), read))) {
                    scan.report(read, MESSAGE);
                }
            }
        }
    }

    private static boolean rank(MethodCallExpr operation) {
        if (operation.getArguments().size() != 1
                || SearchInput.literal(operation.getArgument(0)) instanceof Long number && number <= 0) {
            return false;
        }
        Expression current = operation.getScope().orElse(null);
        for (int step = 0; step < 24 && current != null; step++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr stage)) {
                return false;
            }
            String name = stage.getNameAsString();
            if ((name.equals("stream") || name.equals("parallelStream")) && stage.getArguments().isEmpty()) {
                return stage.getScope().filter(HeapOrder::heap).isPresent();
            }
            if (!STAGES.contains(name)) {
                return false;
            }
            current = stage.getScope().orElse(null);
        }
        return false;
    }

    private static boolean copy(Expression receiver, MethodCallExpr get) {
        if (!receiver.isNameExpr() && !receiver.isObjectCreationExpr() && !receiver.isMethodCallExpr()) {
            return false;
        }
        Expression source = LocalTypes.initialExpression(receiver);
        Expression queue;
        if (source instanceof ObjectCreationExpr creation && creation.getArguments().size() == 1
                && (LibraryTypes.isType(creation.getType(), "java.util.ArrayList")
                || LibraryTypes.isType(creation.getType(), "java.util.LinkedList"))) {
            queue = creation.getArgument(0);
        } else if (source instanceof MethodCallExpr factory && factory.getNameAsString().equals("copyOf")
                && factory.getArguments().size() == 1 && LibrarySymbols.qualified(factory, "java.util.List")) {
            queue = factory.getArgument(0);
        } else {
            return false;
        }
        return heap(queue) && (source == receiver || SearchInput.unchanged(receiver, get));
    }

    private static boolean positive(Expression index) {
        return SearchInput.literal(index) instanceof Long offset && offset > 0;
    }

    private static boolean heap(Expression receiver) {
        Expression value = LocalTypes.initialExpression(receiver);
        if (value instanceof ObjectCreationExpr creation) {
            return QueueTypes.priority(QueueTypes.implementation(creation));
        }
        return LibraryTypes.isType(value, "java.util.PriorityQueue")
                || LibraryTypes.isType(value, "java.util.concurrent.PriorityBlockingQueue");
    }
}
