package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** toMap использует equals. IdentityHashMap и пользовательский компаратор могут различать равные ключи. */
public enum KeyEquality {
    STANDARD,
    CUSTOM,
    UNKNOWN;

    private static final Set<String> MAPS = Set.of("Map", "HashMap", "LinkedHashMap", "ConcurrentHashMap",
            "ConcurrentMap", "WeakHashMap", "EnumMap", "ImmutableMap", "Hashtable");
    private static final Set<String> SETS = Set.of("Set", "HashSet", "LinkedHashSet", "ImmutableSet", "EnumSet",
            "CopyOnWriteArraySet", "KeySetView");
    private static final Set<String> WRAPPERS = Set.of("unmodifiableSet", "unmodifiableMap", "synchronizedSet",
            "synchronizedMap", "unmodifiableSortedMap", "unmodifiableSortedSet", "synchronizedSortedSet",
            "synchronizedSortedMap", "unmodifiableNavigableSet", "unmodifiableNavigableMap", "newSetFromMap");
    private static final Set<String> SORTED = Set.of("TreeMap", "TreeSet", "ConcurrentSkipListMap", "ConcurrentSkipListSet");

    public static KeyEquality of(Expression input, LocalDefinitions definitions) {
        return resolve(Nodes.unwrap(input), definitions, new IdentityHashMap<>(), 0);
    }

    public static KeyEquality resolve(Expression current, LocalDefinitions definitions,
                                      Map<Expression, KeyEquality> visited, int depth) {
        if (depth >= 18 || visited.size() >= 96) {
            return UNKNOWN;
        }
        KeyEquality known = visited.putIfAbsent(current, UNKNOWN);
        if (known != null) {
            return known;
        }
        KeyEquality result = classify(current, definitions, visited, depth);
        visited.put(current, result);
        return result;
    }

    public static KeyEquality classify(Expression current, LocalDefinitions definitions,
                                       Map<Expression, KeyEquality> visited, int depth) {
        if (current instanceof ObjectCreationExpr created) {
            String type = created.getType().getNameAsString();
            if (SORTED.contains(type)) {
                if (created.getArguments().isEmpty()) {
                    return defaultConstructor(type);
                }
                Expression argument = LocalTypes.initialExpression(created.getArgument(0));
                if (argument instanceof MethodCallExpr call && call.getNameAsString().equals("naturalOrder")
                        && LibrarySymbols.on(call, "java.util.Comparator")) {
                    return STANDARD;
                }
                return CUSTOM;
            }
            return byType(type);
        }
        if (current instanceof MethodCallExpr call) {
            String name = call.getNameAsString();
            if (name.equals("collect") && call.getArguments().size() == 1) {
                return new CollectorEquality(definitions).collector(call.getArgument(0), 0);
            }
            if (WRAPPERS.contains(name) && call.getArguments().size() == 1
                    && LibrarySymbols.on(call, "java.util.Collections")) {
                return resolve(Nodes.unwrap(call.getArgument(0)), definitions, visited, depth + 1);
            }
            if ((name.equals("of") || name.equals("ofEntries") || name.equals("copyOf"))
                    && (LibrarySymbols.on(call, "java.util.Map") || LibrarySymbols.on(call, "java.util.Set"))) {
                return STANDARD;
            }
            if (name.equals("keySet") || name.equals("entrySet")) {
                return call.getScope().map(scope -> resolve(Nodes.unwrap(scope), definitions, visited, depth + 1)).orElse(UNKNOWN);
            }
        }
        List<Expression> choices = definitions.alternatives(current);
        if (!choices.isEmpty()) {
            KeyEquality equality = STANDARD;
            for (Expression choice : choices) {
                KeyEquality candidate = resolve(Nodes.unwrap(choice), definitions, visited, depth + 1);
                if (candidate == CUSTOM) {
                    return CUSTOM;
                }
                if (candidate == UNKNOWN) {
                    equality = UNKNOWN;
                }
            }
            return equality;
        }
        return LocalTypes.typeOf(current).map(KeyEquality::byType).orElse(UNKNOWN);
    }

    public static KeyEquality defaultConstructor(String type) {
        return SORTED.contains(type) ? STANDARD : byType(type);
    }

    public static boolean setType(String name) {
        return SETS.contains(name);
    }

    public static KeyEquality byType(String name) {
        if (name.equals("IdentityHashMap") || SORTED.contains(name)) {
            return CUSTOM;
        }
        return MAPS.contains(name) || SETS.contains(name) ? STANDARD : UNKNOWN;
    }
}
