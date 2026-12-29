package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.KeyEquality;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Свойства элементов в точке collect. Уникальность записей Map не означает уникальности их значений. */
public final class StreamUniqueness {
    public record Elements(boolean distinct, boolean uniqueKeys, boolean enumeration, boolean customEquality) {
        public Elements merge(Elements other) {
            return new Elements(distinct && other.distinct, uniqueKeys && other.uniqueKeys,
                    enumeration && other.enumeration, customEquality || other.customEquality);
        }
    }

    private static final Elements UNKNOWN = new Elements(false, false, false, false);
    private static final Elements ENUMS = new Elements(true, false, true, false);
    private static final int LIMIT = 18;
    private static final Set<String> SAME = Set.of("filter", "sequential", "parallel", "unordered", "limit",
            "skip", "sorted", "takeWhile", "dropWhile", "onClose");
    private static final Set<String> ENUM_FACTORIES = Set.of("allOf", "of", "noneOf", "copyOf", "range", "complementOf");
    private static final Set<String> SET_VIEWS = Set.of("newSetFromMap", "unmodifiableSet", "synchronizedSet",
            "synchronizedSortedSet", "unmodifiableSortedSet", "unmodifiableNavigableSet");
    private static final Set<String> LISTS = Set.of("ArrayList", "LinkedList", "Vector", "ArrayDeque");

    private final LocalDefinitions definitions;
    private final MethodCallExpr terminal;
    private int remaining = 96;

    public StreamUniqueness(MethodCallExpr collector) {
        this.definitions = new LocalDefinitions(collector);
        this.terminal = collector;
    }

    public static boolean proves(MethodCallExpr collector) {
        if (!(collector.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("collect") || call.getArguments().size() != 1
                || call.getArgument(0) != collector || call.getScope().isEmpty()) {
            return false;
        }
        Expression key = Nodes.unwrap(collector.getArgument(0));
        Elements input = new StreamUniqueness(collector).stream(call.getScope().orElseThrow(), 0);
        if (input.distinct() && StreamKeySource.identity(key)) {
            return true;
        }
        if (input.uniqueKeys() && entryKey(key)) {
            return true;
        }
        return input.distinct() && input.enumeration() && StreamKeySource.getter(key)
                .filter(name -> name.equals("name") || name.equals("ordinal")).isPresent();
    }

    public static boolean entryKey(Expression key) {
        if (!StreamKeySource.getter(key).filter("getKey"::equals).isPresent()) {
            return false;
        }
        if (!key.isMethodReferenceExpr()) {
            return true;
        }
        String owner = key.asMethodReferenceExpr().getScope().toString();
        return owner.equals("Entry") || owner.equals("Map.Entry") || owner.equals("java.util.Map.Entry");
    }

    public Elements stream(Expression expression, int depth) {
        if (depth >= LIMIT || --remaining < 0) {
            return UNKNOWN;
        }
        Expression current = LocalTypes.initialExpression(expression);
        if (!(current instanceof MethodCallExpr call)) {
            List<Expression> sources = definitions.alternatives(current);
            if (sources.isEmpty()) {
                return new Elements(false, false, EnumElements.element(expression, 0), false);
            }
            Elements result = stream(sources.getFirst(), depth + 1);
            for (int index = 1; index < sources.size(); index++) {
                result = result.merge(stream(sources.get(index), depth + 1));
            }
            return result;
        }
        String method = call.getNameAsString();
        if (call.getArguments().size() == 1 && (method.equals("stream") && LibrarySymbols.on(call, "java.util.Arrays")
                || method.equals("of") && LibrarySymbols.on(call, "java.util.stream.Stream"))) {
            return EnumElements.constants(call.getArgument(0)) ? ENUMS : UNKNOWN;
        }
        Expression before = call.getScope().map(Nodes::unwrap).orElse(null);
        if (before == null) {
            return UNKNOWN;
        }
        if ((method.equals("stream") || method.equals("parallelStream")) && call.getArguments().isEmpty()) {
            return collection(before, depth + 1);
        }
        if (SAME.contains(method)) {
            return stream(before, depth + 1);
        }
        if (method.equals("distinct") && call.getArguments().isEmpty()) {
            Elements upstream = stream(before, depth + 1);
            // У потока с Spliterator.DISTINCT реализация вправе пропустить distinct().
            return new Elements(!upstream.customEquality(), upstream.uniqueKeys(),
                    upstream.enumeration(), upstream.customEquality());
        }
        if (method.equals("map") && call.getArguments().size() == 1) {
            Elements upstream = stream(before, depth + 1);
            Expression projection = Nodes.unwrap(call.getArgument(0));
            if (StreamKeySource.identity(projection)) {
                return new Elements(upstream.distinct(), upstream.uniqueKeys(), upstream.enumeration(), false);
            }
            if (upstream.uniqueKeys() && entryKey(projection)) {
                return new Elements(true, false, false, false);
            }
        }
        return UNKNOWN;
    }

    public Elements collection(Expression input, int depth) {
        if (depth >= LIMIT || --remaining < 0) {
            return UNKNOWN;
        }
        Expression initial = LocalTypes.initialExpression(input);
        if (initial instanceof MethodCallExpr factory) {
            Elements facts = factory(factory, input, depth);
            if (facts != null) {
                return facts;
            }
        }
        if (initial instanceof ObjectCreationExpr created && LISTS.contains(created.getType().getNameAsString())
                && created.getArguments().size() == 1 && LocalTypes.isolatedInitializer(initial, input, terminal)) {
            Elements source = collection(created.getArgument(0), depth + 1);
            return new Elements(source.distinct(), source.uniqueKeys(), source.enumeration(), false);
        }
        String type = LocalTypes.typeOf(input).orElse("");
        boolean set = KeyEquality.setType(type) || type.equals("TreeSet") || type.equals("ConcurrentSkipListSet");
        KeyEquality equality = set ? KeyEquality.of(input, definitions) : KeyEquality.UNKNOWN;
        return new Elements(equality == KeyEquality.STANDARD, false, type.equals("EnumSet")
                || EnumElements.element(input, 0), equality == KeyEquality.CUSTOM);
    }

    public Elements factory(MethodCallExpr call, Expression input, int depth) {
        String name = call.getNameAsString();
        if (ENUM_FACTORIES.contains(name) && LibrarySymbols.on(call, "java.util.EnumSet")) {
            return ENUMS;
        }
        if (call.getArguments().isEmpty() && call.getScope().isPresent()) {
            Expression source = call.getScope().orElseThrow();
            if (name.equals("toList")) {
                Elements stream = stream(source, depth + 1);
                return new Elements(stream.distinct(), stream.uniqueKeys(), stream.enumeration(), false);
            }
            if (name.equals("values")) {
                return new Elements(false, false, EnumElements.element(source, 1), false);
            }
            if (name.equals("keySet") || name.equals("entrySet")) {
                KeyEquality equality = KeyEquality.of(source, definitions);
                boolean standard = equality == KeyEquality.STANDARD;
                return new Elements(standard, standard && name.equals("entrySet"),
                        name.equals("keySet") && EnumElements.element(source, 0), equality == KeyEquality.CUSTOM);
            }
        }
        if ((name.equals("of") || name.equals("copyOf")) && LibrarySymbols.on(call, "java.util.Set")) {
            return new Elements(true, false, EnumElements.element(input, 0), false);
        }
        if (SET_VIEWS.contains(name) && LibrarySymbols.on(call, "java.util.Collections")) {
            KeyEquality equality = KeyEquality.of(call, definitions);
            return new Elements(equality == KeyEquality.STANDARD, false,
                    EnumElements.element(input, 0), equality == KeyEquality.CUSTOM);
        }
        if (call.getArguments().size() != 1) {
            return null;
        }
        Expression values = call.getArgument(0);
        if (name.equals("copyOf") && LibrarySymbols.on(call, "java.util.List")) {
            Elements source = collection(values, depth + 1);
            return new Elements(source.distinct(), source.uniqueKeys(), source.enumeration(), false);
        }
        if ((name.equals("of") && LibrarySymbols.on(call, "java.util.List")
                || name.equals("asList") && LibrarySymbols.on(call, "java.util.Arrays") && LocalTypes.isolatedInitializer(call, input, terminal))
                && EnumElements.constants(values)) {
            return ENUMS;
        }
        return null;
    }
}
