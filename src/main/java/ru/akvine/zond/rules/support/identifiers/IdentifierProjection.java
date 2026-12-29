package ru.akvine.zond.rules.support.identifiers;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Фактический ключ индекса. В выражении toMap(a, b) ключ задаёт a, а не тип b или имя карты. */
public record IdentifierProjection(IdentifierName name, TypeDeclaration<?> owner, Node site) {
    private static final Set<String> INDEX = Set.of("toMap", "toUnmodifiableMap", "toConcurrentMap",
            "groupingBy", "groupingByConcurrent");
    private static final Set<String> ELEMENTS = Set.of("toList", "toSet", "toUnmodifiableList", "toUnmodifiableSet");
    private static final Set<String> UNCHANGED = Set.of("distinct", "sorted", "filter", "peek", "limit",
            "skip", "sequential", "parallel", "unordered", "takeWhile", "dropWhile");
    private static final Set<String> MAPS = Set.of("HashMap", "LinkedHashMap", "TreeMap");
    private static final Set<String> COPIES = Set.of("HashSet", "TreeSet", "LinkedHashSet", "ArrayList", "LinkedList");
    private static final int MAX_LINKS = 12;

    public static IdentifierProjection of(Expression input, boolean map, IdentifierMembers members) {
        Expression current = Nodes.unwrap(input);
        for (int step = 0; step < MAX_LINKS; step++) {
            if (current instanceof ObjectCreationExpr copy && copy.getArguments().size() == 1 && container(copy, map)) {
                current = Nodes.unwrap(copy.getArgument(0));
                continue;
            }
            if (!(current instanceof MethodCallExpr call)) {
                return null;
            }
            String name = call.getNameAsString();
            if (factory(call, map)) {
                if (name.equals("copyOf") && call.getArguments().size() == 1) {
                    current = Nodes.unwrap(call.getArgument(0));
                    continue;
                }
                if (name.equals("of") && call.getArguments().size() == (map ? 2 : 1)) {
                    return fromValue(call.getArgument(0), members);
                }
                return null;
            }
            if (call.getScope().isEmpty()) {
                return null;
            }
            if (name.equals("collect") && call.getArguments().size() == 1
                    && Nodes.unwrap(call.getArgument(0)) instanceof MethodCallExpr collector
                    && LibrarySymbols.on(collector, "java.util.stream.Collectors")) {
                if (map && INDEX.contains(collector.getNameAsString()) && !collector.getArguments().isEmpty()) {
                    return selector(collector.getArgument(0), members);
                }
                if (map || !ELEMENTS.contains(collector.getNameAsString())) {
                    return null;
                }
            } else if (map) {
                return null;
            } else if (name.equals("map") && call.getArguments().size() == 1
                    && IterationBounds.isStream(call.getScope().orElseThrow())) {
                return selector(call.getArgument(0), members);
            } else if (!name.equals("toList") && !UNCHANGED.contains(name)) {
                return null;
            }
            current = Nodes.unwrap(call.getScope().orElseThrow());
        }
        return null;
    }

    public static boolean container(ObjectCreationExpr copy, boolean map) {
        String name = copy.getType().getNameAsString();
        return (map ? MAPS : COPIES).contains(name) && copy.getAnonymousClassBody().isEmpty()
                && LibraryTypes.compatible(copy.getType(), "java.util." + name);
    }

    public static boolean factory(MethodCallExpr call, boolean map) {
        String name = call.getNameAsString();
        if (!name.equals("of") && !name.equals("copyOf")) {
            return false;
        }
        return map ? LibrarySymbols.on(call, "java.util.Map")
                : LibrarySymbols.on(call, "java.util.Set") || LibrarySymbols.on(call, "java.util.List");
    }

    public static IdentifierProjection selector(Expression selector, IdentifierMembers members) {
        Expression current = Nodes.unwrap(selector);
        if (current instanceof LambdaExpr lambda && lambda.getParameters().size() == 1) {
            Expression body = lambda.getExpressionBody().orElse(null);
            IdentifierAccess access = body == null ? null : IdentifierAccess.read(body);
            if (access != null && LocalTypes.findDeclaration(access.receiver()).orElse(null) == lambda.getParameter(0)) {
                return fromValue(body, members);
            }
        }
        if (current instanceof MethodReferenceExpr reference && reference.getScope().isTypeExpr()
                && MethodReferences.receiverName(reference).isEmpty()) {
            String method = reference.getIdentifier();
            String property = method.startsWith("get") && method.length() > 3 && Character.isUpperCase(method.charAt(3))
                    ? Character.toLowerCase(method.charAt(3)) + method.substring(4) : method;
            IdentifierName key = IdentifierName.of(property).orElse(null);
            TypeDeclaration<?> type = reference.getScope().asTypeExpr().getType().toClassOrInterfaceType()
                    .flatMap(members.classes()::resolveType).orElse(null);
            if (key != null && type != null) {
                return new IdentifierProjection(key, type, reference);
            }
        }
        return null;
    }

    public static IdentifierProjection fromValue(Expression value, IdentifierMembers members) {
        IdentifierAccess access = IdentifierAccess.read(value);
        if (access == null) {
            return null;
        }
        TypeDeclaration<?> owner = members.declaringType(access.receiver());
        return owner == null ? null : new IdentifierProjection(access.name(), owner, access.value());
    }
}
