package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.FactoryInputs;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.privacy.LocalMutations.Write;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Origin;
import ru.akvine.zond.rules.support.text.TextSnapshot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.SAFE;

/**
 * Состояние одного локального контейнера непосредственно перед чтением.
 * Точное присваивание вытесняет прежнее значение, возможная запись оставляет оба варианта.
 */
public final class ContainerValues {
    public enum Kind {
        ARRAY, SEQUENCE, MAP, TEXT
    }

    private static final Set<String> MAPS = Set.of("HashMap", "TreeMap", "LinkedHashMap", "ConcurrentHashMap",
            "Properties", "EnumMap", "Hashtable", "WeakHashMap", "IdentityHashMap", "ConcurrentSkipListMap");
    private static final Set<String> SEQUENCES = Set.of("ArrayList", "LinkedList", "ArrayDeque", "Vector",
            "Stack", "CopyOnWriteArrayList", "HashSet", "LinkedHashSet", "TreeSet");
    private static final Set<String> READS = Set.of("get", "getFirst", "getLast", "getOrDefault", "getProperty",
            "values", "keySet", "entrySet", "peek", "peekFirst", "peekLast");
    private static final int MAX_WRITES = 512;
    private static final int MAX_SLOTS = 512;
    private final LocalMutations mutations;
    private final DiagnosticPaths paths;

    public ContainerValues(LocalMutations mutations, DiagnosticPaths paths) {
        this.mutations = mutations;
        this.paths = paths;
    }

    public static boolean reads(MethodCallExpr method) {
        return method.getScope().isPresent() && READS.contains(method.getNameAsString());
    }

    public static Kind kind(Expression initial) {
        if (initial instanceof ArrayInitializerExpr || initial instanceof ArrayCreationExpr) {
            return Kind.ARRAY;
        }
        if (initial instanceof ObjectCreationExpr object) {
            String name = object.getType().getNameAsString();
            if (MAPS.contains(name)) {
                return Kind.MAP;
            }
            if (SEQUENCES.contains(name)) {
                return Kind.SEQUENCE;
            }
            if (name.equals("StringBuilder") || name.equals("StringBuffer") || name.equals("StringJoiner")) {
                return Kind.TEXT;
            }
        }
        if (initial instanceof MethodCallExpr call) {
            return switch (call.getNameAsString()) {
                case "of" -> immutableFactory(call);
                case "singletonMap", "emptyMap" -> factory(call, "Collections") ? Kind.MAP : null;
                case "asList" -> factory(call, "Arrays") ? Kind.SEQUENCE : null;
                case "singletonList", "emptyList", "singleton" -> factory(call, "Collections") ? Kind.SEQUENCE : null;
                default -> null;
            };
        }
        return null;
    }

    public static Kind immutableFactory(MethodCallExpr call) {
        if (factory(call, "Map")) {
            return Kind.MAP;
        }
        return factory(call, "List") || factory(call, "Set") ? Kind.SEQUENCE : null;
    }

    public static boolean factory(MethodCallExpr call, String type) {
        return MethodCalls.isStaticCallOn(call, "java.util." + type);
    }

    /** Внутри Collection.toString() и Map.toString() сам массив выводится по идентичности. */
    public static boolean arrayIdentity(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        while (value.isCastExpr()) {
            if (value.asCastExpr().getType().isArrayType()) {
                return true;
            }
            value = Nodes.unwrap(value.asCastExpr().getExpression());
        }
        return value.isArrayInitializerExpr() || value.isArrayCreationExpr()
                || (value.isNameExpr() || value.isFieldAccessExpr())
                && LibraryTypes.declared(value).filter(type -> type.isArrayType()).isPresent();
    }

    public Optional<PrivateValue> evaluate(Expression source, Expression site, RenderObservation observation) {
        Expression receiver = Nodes.unwrap(source);
        Expression initial = LocalTypes.initialExpression(receiver);
        Kind kind = kind(initial);
        if (receiver == site && (kind == Kind.TEXT || kind == null && (initial.isMethodCallExpr() || initial.isNameExpr()))) {
            Optional<TextSnapshot> text = TextSnapshot.of(receiver, observation.at(), null);
            if (text.isPresent()) {
                PrivateValue result = SAFE;
                for (Expression input : text.get().inputs()) {
                    result = result.or(observation.snapshot().apply(input));
                }
                return Optional.of(result.indirect(text.get().conditional()));
            }
        }
        if (kind == null) {
            return Optional.empty();
        }
        List<Write> writes = mutations.before(receiver, observation.at());
        if (writes.size() > MAX_WRITES) {
            return Optional.empty();
        }
        Function<Expression, PrivateValue> element = observation::element;
        if (kind == Kind.TEXT) {
            element = observation.snapshot();
        } else if (observation.format() == DiagnosticFlow.RenderFormat.TEXT && receiver == site
                && (kind == Kind.SEQUENCE || kind == Kind.MAP)) {
            element = item -> arrayIdentity(item) ? SAFE : observation.element(item);
        }
        State state = new State(kind, observation.facts(), element, observation::key);
        state.initialize(initial);
        for (Write write : writes) {
            state.apply(write, write.conditional(observation.at()));
        }
        return Optional.of(state.select(site, receiver == site).indirect(false));
    }

    public final class State {
        private final Kind kind;
        private final ArgumentFacts facts;
        private final Function<Expression, PrivateValue> evaluator;
        private final Function<Expression, PrivateValue> keyEvaluator;
        private final Map<Object, Entry> indexed = new LinkedHashMap<>();
        private final List<PrivateValue> ordered = new ArrayList<>();
        private PrivateValue unknown = SAFE;
        private boolean uncertainOrder;

        public State(Kind kind, ArgumentFacts facts, Function<Expression, PrivateValue> evaluator,
                     Function<Expression, PrivateValue> keyEvaluator) {
            this.keyEvaluator = keyEvaluator;
            this.kind = kind;
            this.facts = facts;
            this.evaluator = evaluator;
        }

        public void initialize(Expression initial) {
            if (initial instanceof MethodCallExpr factory) {
                List<Expression> args = factory.getArguments();
                if (kind == Kind.MAP) {
                    for (int i = 0; i + 1 < args.size() && i < MAX_SLOTS * 2; i += 2) {
                        put(args.get(i), args.get(i + 1), false);
                    }
                } else if (args.size() == 1 && (factory.getNameAsString().equals("asList")
                        || factory.getNameAsString().equals("of")) && arrayIdentity(args.getFirst())) {
                    sequence(FactoryInputs.arguments(factory).values());
                } else {
                    sequence(args);
                }
            } else if (initial instanceof ArrayInitializerExpr array) {
                sequence(array.getValues());
            } else if (initial instanceof ArrayCreationExpr array) {
                array.getInitializer().ifPresent(values -> sequence(values.getValues()));
            } else if (initial instanceof ObjectCreationExpr object) {
                for (Expression argument : object.getArguments()) {
                    if (!argument.isIntegerLiteralExpr()) {
                        unknown = unknown.or(evaluator.apply(argument));
                    }
                }
            }
        }

        public void sequence(List<Expression> values) {
            for (int i = 0; i < Math.min(MAX_SLOTS, values.size()); i++) {
                PrivateValue item = evaluator.apply(values.get(i));
                if (kind == Kind.ARRAY) {
                    indexed.put((long) i, new Entry(SAFE, item));
                } else {
                    ordered.add(item);
                }
            }
        }

        public void apply(Write write, boolean conditional) {
            String name = write.operation();
            if (name.equals("clear") || kind == Kind.TEXT && name.equals("setLength") && index(write.value()) == 0) {
                if (!conditional) {
                    indexed.clear();
                    ordered.clear();
                    uncertainOrder = false;
                    unknown = SAFE;
                } else {
                    indexed.replaceAll((key, entry) -> entry.conditional());
                    ordered.replaceAll(value -> value.indirect(true));
                    unknown = unknown.indirect(true);
                }
                return;
            }
            if (write.value() == null) {
                return;
            }
            switch (kind) {
                case ARRAY, MAP -> updateIndexed(write, conditional);
                case SEQUENCE -> updateSequence(write, conditional);
                case TEXT -> {
                    if (name.equals("append") || name.equals("insert") || name.equals("replace")) {
                        Expression part = write.site() instanceof MethodCallExpr call && name.equals("append")
                                ? call.getArgument(0) : write.value();
                        unknown = unknown.or(value(part, conditional));
                    }
                }
            }
        }

        public void updateIndexed(Write write, boolean conditional) {
            switch (write.operation()) {
                case "put", "set", "setProperty", "putIfAbsent", "replace" -> {
                    if (write.key() != null) {
                        boolean optional = write.operation().equals("putIfAbsent") || write.operation().equals("replace");
                        Object key = facts.constant(write.key()).orElse(null);
                        if (write.operation().equals("putIfAbsent") && indexed.containsKey(key)) {
                            return;
                        }
                        put(write.key(), write.value(), conditional || optional);
                    }
                }
                case "remove" -> {
                    Object key = facts.constant(write.key() == null ? write.value() : write.key()).orElse(null);
                    if (conditional || write.key() != null) {
                        indexed.computeIfPresent(key, (k, entry) -> entry.conditional());
                    } else {
                        indexed.remove(key);
                    }
                }
                case "putAll" -> unknown = unknown.or(value(write.value(), conditional));
                default -> {
                }
            }
        }

        public void put(Expression key, Expression input, boolean conditional) {
            Object slot = facts.constant(key).orElse(null);
            PrivateValue data = value(input, conditional);
            if (slot instanceof String label && !data.disclosed() && !data.safe()) {
                data = DiagnosticLabels.key(label, Origin.CONTAINER).indirect(conditional);
            }
            PrivateValue name = kind == Kind.MAP && !arrayIdentity(key) ? keyEvaluator.apply(key) : SAFE;
            Entry entry = new Entry(name, data);
            if (slot == null) {
                unknown = unknown.or(data.indirect(true));
                if (name.disclosed()) {
                    indexed.put(new Object(), new Entry(name.indirect(conditional), SAFE));
                }
            } else if (conditional) {
                indexed.merge(slot, entry, Entry::merge);
            } else {
                indexed.put(slot, entry);
            }
        }

        public void updateSequence(Write write, boolean conditional) {
            int position = index(write.key());
            switch (write.operation()) {
                case "set" -> {
                    PrivateValue next = value(write.value(), conditional);
                    if (position >= 0 && position < ordered.size() && !uncertainOrder) {
                        PrivateValue old = ordered.get(position);
                        ordered.set(position, conditional ? old.indirect(true).or(next) : next);
                    } else {
                        unknown = unknown.or(next.indirect(true));
                    }
                }
                case "add", "addFirst", "addLast", "push", "offer" -> {
                    boolean first = write.operation().equals("addFirst") || write.operation().equals("push");
                    uncertainOrder |= conditional || write.key() != null && position < 0;
                    int at = position >= 0 && position <= ordered.size() ? position : ordered.size();
                    ordered.add(first ? 0 : at, value(write.value(), conditional));
                }
                case "addAll" -> {
                    uncertainOrder = true;
                    unknown = unknown.or(value(write.value(), conditional));
                }
                case "remove" -> {
                    int at = index(write.value());
                    if (at >= 0 && at < ordered.size() && !conditional && !uncertainOrder) {
                        ordered.remove(at);
                    } else {
                        uncertainOrder = true;
                    }
                }
                default -> {
                }
            }
        }

        public int index(Expression key) {
            if (key == null) {
                return -1;
            }
            return facts.constant(key).filter(Long.class::isInstance).map(Long.class::cast)
                    .filter(position -> position >= 0 && position <= Integer.MAX_VALUE).map(Long::intValue).orElse(-1);
        }

        public PrivateValue value(Expression input, boolean conditional) {
            return paths.through(evaluator.apply(input).indirect(conditional), input, "Значение помещено в контейнер");
        }

        public PrivateValue select(Expression site, boolean entire) {
            if (entire) {
                return collect(true, true);
            }
            if (site.isArrayAccessExpr()) {
                return read(site.asArrayAccessExpr().getIndex(), null);
            }
            MethodCallExpr call = site.asMethodCallExpr();
            String name = call.getNameAsString();
            if (name.equals("keySet") || name.equals("values") || name.equals("entrySet")) {
                return collect(!name.equals("values"), !name.equals("keySet"));
            }
            if (call.getArguments().isEmpty()) {
                return at(name.endsWith("Last") ? ordered.size() - 1 : 0);
            }
            return read(call.getArgument(0), call.getArguments().size() == 2 ? call.getArgument(1) : null);
        }

        public PrivateValue read(Expression expression, Expression fallback) {
            Object key = facts.constant(expression).orElse(null);
            if (kind == Kind.SEQUENCE && key instanceof Long) {
                return at(index(expression));
            }
            if (key == null) {
                PrivateValue result = collect(false, true).indirect(true);
                return fallback == null ? result : result.or(value(fallback, true));
            }
            Entry entry = indexed.get(key);
            if (entry != null) {
                return unknown.or(entry.value());
            }
            return fallback == null ? unknown : unknown.or(value(fallback, false));
        }

        public PrivateValue at(int position) {
            if (uncertainOrder || position < 0 || position >= ordered.size()) {
                return collect(false, true).indirect(true);
            }
            return unknown.or(ordered.get(position));
        }

        public PrivateValue collect(boolean names, boolean values) {
            PrivateValue result = values ? unknown : SAFE;
            for (Entry entry : indexed.values()) {
                if (names) {
                    result = result.or(entry.name());
                }
                if (values) {
                    result = result.or(entry.value());
                }
            }
            if (values) {
                for (PrivateValue item : ordered) {
                    result = result.or(item);
                }
            }
            return result;
        }
    }

    public record Entry(PrivateValue name, PrivateValue value) {
        public Entry conditional() {
            return new Entry(name.indirect(true), value.indirect(true));
        }

        public Entry merge(Entry next) {
            return new Entry(name.indirect(true).or(next.name()), value.indirect(true).or(next.value()));
        }
    }
}
