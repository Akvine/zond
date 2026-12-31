package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Nodes;

/** Методы JDK, которым требуется сам массив varargs. Отдельный null-элемент имеет другой контракт. */
public enum VarargsFactory {
    REFERENCE,
    INT,
    LONG,
    DOUBLE,
    NONE;

    public static VarargsFactory of(MethodCallExpr call) {
        if (call.getArguments().size() == 2 && call.getNameAsString().equals("addAll")
                && LibrarySymbols.on(call, "java.util.Collections")) {
            return REFERENCE;
        }
        if (call.getArguments().size() != 1) {
            return NONE;
        }
        return switch (call.getNameAsString()) {
            case "asList" -> LibrarySymbols.on(call, "java.util.Arrays") ? REFERENCE : NONE;
            case "allOf", "anyOf" -> LibrarySymbols.on(call, "java.util.concurrent.CompletableFuture")
                    ? REFERENCE : NONE;
            case "of" -> stream(call);
            default -> NONE;
        };
    }

    public static VarargsFactory stream(MethodCallExpr call) {
        if (LibrarySymbols.on(call, "java.util.stream.Stream")) {
            return REFERENCE;
        }
        if (LibrarySymbols.on(call, "java.util.stream.IntStream")) {
            return INT;
        }
        if (LibrarySymbols.on(call, "java.util.stream.LongStream")) {
            return LONG;
        }
        return LibrarySymbols.on(call, "java.util.stream.DoubleStream") ? DOUBLE : NONE;
    }

    public static boolean rejectsArray(MethodCallExpr call, FlowState state, ArrayContents arrays) {
        VarargsFactory factory = of(call);
        if (factory == NONE) {
            return false;
        }
        Expression input = Nodes.unwrap(call.getArgument(call.getArguments().size() - 1));
        if (input.isNullLiteralExpr()) {
            return true;
        }
        String type = arrays.staticType(input, state);
        return switch (factory) {
            case INT -> type.equals("int[]");
            case LONG -> type.equals("long[]");
            case DOUBLE -> type.equals("double[]");
            case REFERENCE -> ArrayContents.spreads(call, type);
            case NONE -> false;
        };
    }
}
