package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Источник обхода. У представления карты и у исходной карты общий маркер структурных изменений. */
public record IterationView(Node root, Kind kind, Integer size) {
    public enum Kind {
        NORMAL, READ_ONLY, FIXED, SNAPSHOT, CONCURRENT
    }

    private static final Set<String> FIELDS = Set.of("values", "entrySet", "keySet", "navigableKeySet",
            "descendingKeySet", "descendingMap", "descendingSet", "reversed");
    private static final Set<String> SNAPSHOTS = Set.of("CopyOnWriteArrayList", "CopyOnWriteArraySet");
    private static final Set<String> CONCURRENT = Set.of("ConcurrentMap", "ConcurrentHashMap", "ConcurrentNavigableMap",
            "ConcurrentSkipListMap", "ConcurrentSkipListSet", "ConcurrentLinkedQueue", "ConcurrentLinkedDeque",
            "BlockingQueue", "BlockingDeque", "LinkedBlockingQueue", "LinkedBlockingDeque", "ArrayBlockingQueue",
            "PriorityBlockingQueue", "DelayQueue", "LinkedTransferQueue", "TransferQueue");
    private static final Set<String> COPY = Set.of("ArrayList", "LinkedList", "Vector", "ArrayDeque", "Stack",
            "CopyOnWriteArrayList", "CopyOnWriteArraySet", "HashSet", "LinkedHashSet", "HashMap", "LinkedHashMap",
            "TreeSet", "TreeMap");
    private static final Set<String> SINGLETON = Set.of("singleton", "singletonList", "singletonMap");
    private static final Set<String> EMPTY = Set.of("emptyList", "emptySet", "emptyMap", "emptySortedMap",
            "emptySortedSet", "emptyNavigableMap", "emptyNavigableSet");

    public static IterationView of(Expression collection) {
        return read(Nodes.unwrap(collection), 0);
    }

    public boolean concurrent() {
        return kind == Kind.SNAPSHOT || kind == Kind.CONCURRENT;
    }

    public boolean same(IterationView other) {
        return root == other.root || origin().equals(other.origin());
    }

    public IterationOrigin origin() {
        if (root instanceof VariableDeclarator variable && variable.getInitializer().isPresent()
                && variable.getParentNode().filter(parent -> parent instanceof VariableDeclarationExpr).isPresent()
                && !ConstantValues.isReassigned(variable)) {
            Expression initial = Nodes.unwrap(variable.getInitializer().get());
            if (initial.isFieldAccessExpr() || initial.isMethodCallExpr()) {
                return IterationOrigin.of(initial);
            }
        }
        return IterationOrigin.of(root);
    }

    public static boolean view(MethodCallExpr call) {
        return FIELDS.contains(call.getNameAsString()) && call.getArguments().isEmpty() && call.getScope().isPresent();
    }

    private static IterationView read(Expression expression, int depth) {
        Node root = LocalTypes.aliasRoot(expression).orElse(expression);
        if (depth >= 8) {
            return new IterationView(root, Kind.NORMAL, null);
        }
        Expression value = LocalTypes.initialExpression(expression);
        if (value == expression && root instanceof VariableDeclarator variable && ConstantDeclarations.stable(variable)
                && variable.getInitializer().isPresent()) {
            value = Nodes.unwrap(variable.getInitializer().get());
        }
        if (value instanceof MethodCallExpr call) {
            if (view(call)) {
                return read(Nodes.unwrap(call.getScope().get()), depth + 1);
            }
            String name = call.getNameAsString();
            if (ListStorage.slice(call)) {
                IterationView source = read(Nodes.unwrap(call.getScope().orElseThrow()), depth + 1);
                Integer first = number(call.getArgument(0));
                Integer end = number(call.getArgument(1));
                Integer length = first != null && end != null && first >= 0 && end >= first ? end - first : null;
                return new IterationView(root, source.kind(), length);
            }
            if (ListStorage.wrapper(call) || (name.startsWith("unmodifiable") || name.startsWith("synchronized"))
                    && call.getArguments().size() == 1 && LibrarySymbols.qualified(call, "java.util.Collections")) {
                IterationView source = read(Nodes.unwrap(call.getArgument(0)), depth + 1);
                Kind mode = !name.startsWith("unmodifiable") ? source.kind
                        : source.concurrent() ? Kind.SNAPSHOT : Kind.READ_ONLY;
                return new IterationView(source.root, mode, source.size);
            }
            if (name.equals("asList") && LibrarySymbols.qualified(call, "java.util.Arrays")) {
                return new IterationView(root, Kind.FIXED, length(call));
            }
            if (name.equals("of") || name.equals("copyOf") || name.equals("ofEntries")) {
                for (String type : List.of("List", "Set", "Map")) {
                    if (LibrarySymbols.qualified(call, "java.util." + type)) {
                        Integer size = name.equals("copyOf") ? input(call, depth) : length(call);
                        if (name.equals("of") && type.equals("Map") && size != null) {
                            size /= 2;
                        }
                        return new IterationView(root, Kind.READ_ONLY, size);
                    }
                }
            }
            if ((SINGLETON.contains(name) || EMPTY.contains(name) || name.equals("nCopies"))
                    && LibrarySymbols.qualified(call, "java.util.Collections")) {
                Integer count;
                if (name.equals("nCopies")) {
                    count = call.getArguments().isEmpty() ? null : number(call.getArgument(0));
                } else {
                    count = SINGLETON.contains(name) ? 1 : 0;
                }
                return new IterationView(root, Kind.READ_ONLY, count);
            }
            if (name.equals("toList") && call.getArguments().isEmpty() && call.getScope().isPresent()
                    && LibraryTypes.isType(call.getScope().get(), "java.util.stream.Stream")) {
                return new IterationView(root, Kind.READ_ONLY, null);
            }
        }
        if (value instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isEmpty()) {
            String type = creation.getType().getNameAsString();
            Integer count = null;
            if (COPY.contains(type) && LibraryTypes.isType(creation.getType(),
                    (SNAPSHOTS.contains(type) ? "java.util.concurrent." : "java.util.") + type)) {
                if (creation.getArguments().isEmpty()) {
                    count = 0;
                } else if (creation.getArguments().size() == 1) {
                    count = read(Nodes.unwrap(creation.getArgument(0)), depth + 1).size;
                }
            }
            return new IterationView(root, mode(type), count);
        }
        return new IterationView(root, mode(LocalTypes.typeOf(expression).orElse("")), null);
    }

    private static Kind mode(String type) {
        if (SNAPSHOTS.contains(type)) {
            return Kind.SNAPSHOT;
        }
        return CONCURRENT.contains(type) ? Kind.CONCURRENT : Kind.NORMAL;
    }

    private static Integer input(MethodCallExpr call, int depth) {
        return call.getArguments().size() == 1 ? read(Nodes.unwrap(call.getArgument(0)), depth + 1).size : null;
    }

    private static Integer length(MethodCallExpr call) {
        if (call.getArguments().size() != 1) {
            return call.getArguments().size();
        }
        Expression argument = LocalTypes.initialExpression(call.getArgument(0));
        if (argument instanceof ArrayInitializerExpr array) {
            return array.getValues().size();
        }
        if (argument instanceof ArrayCreationExpr array) {
            if (array.getElementType().isPrimitiveType() && array.getLevels().size() == 1) {
                return 1;
            }
            if (array.getInitializer().isPresent()) {
                return array.getInitializer().get().getValues().size();
            }
            return array.getLevels().get(0).getDimension().map(IterationView::number).orElse(null);
        }
        return LocalTypes.typeOf(call.getArgument(0)).orElse("").endsWith("[]") ? null : 1;
    }

    public static Integer number(Expression expression) {
        Object value = ConstantValues.evaluate(expression).orElse(null);
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            long number = ((Number) value).longValue();
            if (number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE) {
                return (int) number;
            }
        }
        return null;
    }
}
