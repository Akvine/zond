package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.PrimitiveType;
import com.github.javaparser.ast.type.Type;

import java.util.Optional;
import java.util.Set;

/** IntStream передаёт int, а IntStream.boxed() и Stream.of(1) передают Integer. */
public final class PrimitiveStreamElements {
    private static final Set<String> FACTORIES = Set.of("range", "rangeClosed", "of", "empty", "iterate", "generate");
    private static final Set<String> PRESERVING = Set.of("filter", "peek", "sorted", "distinct", "skip", "limit",
            "takeWhile", "dropWhile", "sequential", "parallel", "unordered", "map", "onClose");

    private PrimitiveStreamElements() {
    }

    /** Подстановка служит только выбору перегрузки. У синтетического параметра нет узла типа в исходнике. */
    public static ErasedParameter input(MethodCallExpr operation) {
        Expression source = ElementTypes.callbackSource(operation).orElse(null);
        if (source == null) {
            return null;
        }
        Optional<Type> primitive = of(source);
        if (primitive.isPresent()) {
            return ErasedParameter.of(primitive.get(), false);
        }
        if (!(source instanceof MethodCallExpr call) || !FactoryElements.factory(call)
                || call.getTypeArguments().isPresent() || call.getArguments().isEmpty()
                || call.getArguments().size() > 16 || call.getNameAsString().equals("stream")) {
            return null;
        }
        String inferred = null;
        for (Expression argument : call.getArguments()) {
            Expression value = Nodes.unwrap(argument);
            String current = null;
            if (value.isLiteralExpr()) {
                current = boxedLiteral(value);
            } else if (LibraryTypes.declared(value).orElse(null) instanceof PrimitiveType scalar) {
                current = scalar.toBoxedType().getNameAsString();
            }
            if (current == null || inferred != null && !inferred.equals(current)) {
                return null;
            }
            inferred = current;
        }
        return new ErasedParameter(inferred, "java.lang." + inferred, 0);
    }

    public static Optional<Type> of(Expression source) {
        Expression current = source;
        boolean boxed = false;
        boolean mapped = false;
        for (int step = 0; step < 16; step++) {
            PrimitiveType element;
            if (current instanceof MethodCallExpr call) {
                String name = call.getNameAsString();
                if (name.equals("boxed") || PRESERVING.contains(name)) {
                    if (call.getScope().isEmpty()) {
                        return Optional.empty();
                    }
                    if (name.equals("boxed")) {
                        // Между boxed и потребителем map мог изменить ссылочный тип.
                        if (mapped) {
                            return Optional.empty();
                        }
                        boxed = true;
                    }
                    mapped |= name.equals("map");
                    current = Nodes.unwrap(call.getScope().get());
                    continue;
                }
                element = elementOf(call);
            } else {
                Type type = LibraryTypes.declared(current).orElse(null);
                element = declared(type);
            }
            if (element == null) {
                return Optional.empty();
            }
            return Optional.of(boxed ? element.toBoxedType() : element);
        }
        return Optional.empty();
    }

    public static PrimitiveType elementOf(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (FACTORIES.contains(name)) {
            if (LibrarySymbols.on(call, "java.util.stream.IntStream")) {
                return PrimitiveType.intType();
            }
            if (LibrarySymbols.on(call, "java.util.stream.LongStream")) {
                return PrimitiveType.longType();
            }
            if (LibrarySymbols.on(call, "java.util.stream.DoubleStream")) {
                return PrimitiveType.doubleType();
            }
        }
        if (name.equals("stream") && !call.getArguments().isEmpty() && LibrarySymbols.on(call, "java.util.Arrays")) {
            Expression array = Nodes.unwrap(call.getArgument(0));
            Type type = array.isArrayCreationExpr() && array.asArrayCreationExpr().getLevels().size() == 1
                    ? array.asArrayCreationExpr().getElementType()
                    : LibraryTypes.declared(array).filter(Type::isArrayType)
                    .map(value -> value.asArrayType().getComponentType()).orElse(null);
            return type instanceof PrimitiveType primitive ? primitive : null;
        }
        PrimitiveType result = switch (name) {
            case "mapToInt", "flatMapToInt", "mapMultiToInt" -> PrimitiveType.intType();
            case "mapToLong", "flatMapToLong", "mapMultiToLong", "asLongStream" -> PrimitiveType.longType();
            case "mapToDouble", "flatMapToDouble", "mapMultiToDouble", "asDoubleStream" -> PrimitiveType.doubleType();
            default -> null;
        };
        return result != null && call.getScope().filter(IterationBounds::isStream).isPresent() ? result : null;
    }

    public static PrimitiveType declared(Type type) {
        if (!(type instanceof ClassOrInterfaceType named) || !named.getNameAsString().endsWith("Stream")
                || !LibraryTypes.compatible(type, "java.util.stream." + named.getNameAsString())) {
            return null;
        }
        return switch (named.getNameAsString()) {
            case "IntStream" -> PrimitiveType.intType();
            case "LongStream" -> PrimitiveType.longType();
            case "DoubleStream" -> PrimitiveType.doubleType();
            default -> null;
        };
    }

    public static String boxedLiteral(Expression value) {
        String name;
        if (value.isStringLiteralExpr() || value.isTextBlockLiteralExpr()) {
            name = "String";
        } else if (value.isIntegerLiteralExpr()) {
            name = "Integer";
        } else if (value.isLongLiteralExpr()) {
            name = "Long";
        } else if (value.isCharLiteralExpr()) {
            name = "Character";
        } else if (value.isBooleanLiteralExpr()) {
            name = "Boolean";
        } else if (value.isDoubleLiteralExpr()) {
            String text = value.asDoubleLiteralExpr().getValue();
            name = text.endsWith("f") || text.endsWith("F") ? "Float" : "Double";
        } else {
            return null;
        }
        return name;
    }
}
