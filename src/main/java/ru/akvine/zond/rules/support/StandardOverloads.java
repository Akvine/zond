package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Выбор одноаргументной перегрузки для примитивов и стандартных типов Java без загрузки классов проекта. */
public final class StandardOverloads {
    private static final Map<Class<?>, Class<?>> BOXED = Map.of(boolean.class, Boolean.class, byte.class, Byte.class,
            short.class, Short.class, int.class, Integer.class, long.class, Long.class, float.class, Float.class,
            double.class, Double.class, char.class, Character.class);
    private static final Map<Class<?>, Class<?>> UNBOXED = unboxed();
    private static final List<Class<?>> NUMBERS = List.of(byte.class, short.class, int.class, long.class,
            float.class, double.class);
    private static final Map<String, Class<?>> TYPES = knownTypes();

    public record Candidate(MethodDeclaration declaration, Class<?> parameter) {}

    private StandardOverloads() {
    }

    public static Map<Class<?>, Class<?>> unboxed() {
        Map<Class<?>, Class<?>> result = new HashMap<>();
        BOXED.forEach((key, value) -> result.put(value, key));
        return Map.copyOf(result);
    }

    public static Map<String, Class<?>> knownTypes() {
        Map<String, Class<?>> types = new HashMap<>();
        BOXED.forEach((primitive, wrapper) -> {
            types.put(primitive.getSimpleName(), primitive);
            types.put(wrapper.getSimpleName(), wrapper);
        });
        for (Class<?> type : List.of(Object.class, Number.class, String.class, StringBuilder.class, StringBuffer.class,
                CharSequence.class, Comparable.class, Cloneable.class, java.io.Serializable.class, Iterable.class,
                java.util.Collection.class, java.util.List.class, java.util.Set.class, java.util.Map.class,
                java.util.ArrayList.class, java.util.LinkedList.class, java.util.HashSet.class, java.util.HashMap.class,
                java.util.SortedSet.class, java.util.SortedMap.class, java.util.Deque.class, java.util.Queue.class,
                java.math.BigInteger.class, java.math.BigDecimal.class, java.time.LocalDate.class, java.time.Instant.class)) {
            types.put(type.getSimpleName(), type);
        }
        return Map.copyOf(types);
    }

    public static Optional<MethodDeclaration> select(MethodCallExpr site, List<MethodDeclaration> declarations) {
        if (site.getArguments().size() != 1 || declarations.size() < 2 || declarations.size() > 32
                || site.getTypeArguments().isPresent()) {
            return Optional.empty();
        }
        Expression input = Nodes.unwrap(site.getArgument(0));
        Node node = LocalTypes.findDeclaration(input).orElse(null);
        Type type = node instanceof Parameter parameter && parameter.getType().isUnknownType()
                ? ElementTypes.of(parameter).orElse(null) : LibraryTypes.declarationType(node).orElse(null);
        if (input.isCastExpr()) {
            type = input.asCastExpr().getType();
        }
        if (type != null && !type.isVarType() && !ElementTypes.isTypeVariable(type)) {
            return select(ErasedParameter.of(type, false), declarations);
        }
        if (node instanceof Parameter parameter && parameter.getType().isUnknownType()
                && parameter.getParentNode().orElse(null) instanceof LambdaExpr lambda
                && lambda.getParameters().size() == 1
                && lambda.getParentNode().orElse(null) instanceof MethodCallExpr operation) {
            ErasedParameter scalar = PrimitiveStreamElements.input(operation);
            return scalar == null ? Optional.empty() : select(scalar, declarations);
        }
        if (input.isLiteralExpr()) {
            String name = LocalTypes.typeOf(input).orElse("");
            return select(new ErasedParameter(name, "", 0), declarations);
        }
        return Optional.empty();
    }

    /** Сначала пробуем строгое преобразование, только затем упаковку или распаковку. */
    public static Optional<MethodDeclaration> select(ErasedParameter parameter, List<MethodDeclaration> declarations) {
        Class<?> from = standard(parameter);
        if (from == null || declarations.size() > 32) {
            return Optional.empty();
        }
        List<Candidate> strict = new ArrayList<>();
        List<Candidate> loose = new ArrayList<>();
        for (MethodDeclaration declaration : declarations) {
            if (declaration.getParameters().size() != 1) {
                continue;
            }
            Parameter argument = declaration.getParameter(0);
            if (argument.isVarArgs() || !declaration.getTypeParameters().isEmpty()
                    || ElementTypes.isTypeVariable(argument.getType())) {
                return Optional.empty();
            }
            Class<?> target = standard(ErasedParameter.of(argument.getType(), false));
            if (target == null) {
                return Optional.empty();
            }
            if (widens(from, target)) {
                strict.add(new Candidate(declaration, target));
            } else if (converts(from, target)) {
                loose.add(new Candidate(declaration, target));
            }
        }
        List<Candidate> applicable = strict.isEmpty() ? loose : strict;
        MethodDeclaration best = null;
        for (Candidate candidate : applicable) {
            if (applicable.stream().allMatch(other -> widens(candidate.parameter(), other.parameter()))) {
                if (best != null) {
                    return Optional.empty();
                }
                best = candidate.declaration();
            }
        }
        return Optional.ofNullable(best);
    }

    public static Class<?> standard(ErasedParameter value) {
        Class<?> type = TYPES.get(value.name());
        if (type == null) {
            return null;
        }
        boolean implicit = value.qualified().isEmpty() && (type.isPrimitive() || type.getPackageName().equals("java.lang"));
        if (!implicit && !type.getName().equals(value.qualified())) {
            return null;
        }
        return asArray(type, value.dimensions());
    }

    public static Class<?> asArray(Class<?> element, int dimensions) {
        if (element == null || dimensions < 0 || dimensions > 32) {
            return null;
        }
        Class<?> type = element;
        for (int i = 0; i < dimensions; i++) {
            type = type.arrayType();
        }
        return type;
    }

    public static Class<?> named(String name) {
        return TYPES.get(name);
    }

    public static Class<?> primitive(Class<?> type) {
        return type.isPrimitive() ? type : UNBOXED.get(type);
    }

    public static Class<?> boxed(Class<?> type) {
        return BOXED.getOrDefault(type, type);
    }

    public static boolean converts(Class<?> from, Class<?> target) {
        if (from.isPrimitive() == target.isPrimitive()) {
            return false;
        }
        Class<?> converted = from.isPrimitive() ? BOXED.get(from) : UNBOXED.get(from);
        return converted != null && widens(converted, target);
    }

    public static boolean widens(Class<?> from, Class<?> target) {
        if (from == target || target.isAssignableFrom(from)) {
            return true;
        }
        if (from == char.class) {
            return NUMBERS.indexOf(target) >= NUMBERS.indexOf(int.class);
        }
        int index = NUMBERS.indexOf(from);
        return index >= 0 && NUMBERS.indexOf(target) > index;
    }
}
