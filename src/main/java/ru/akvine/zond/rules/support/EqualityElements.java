package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;

import java.util.Optional;
import java.util.Set;

/** Тип сравниваемого элемента с учётом источника и терминальной операции потока. */
public final class EqualityElements {
    private static final Set<String> KEEP_TYPE = Set.of("filter", "peek", "limit", "skip", "sorted", "sequential",
            "parallel", "unordered", "takeWhile", "dropWhile", "distinct", "onClose");
    private static final Set<String> SETS = Set.of("HashSet", "LinkedHashSet", "CopyOnWriteArraySet");
    private static final Set<String> SOURCES = Set.of("Collection", "List", "Set", "Queue", "Deque", "HashSet",
            "ArrayList", "LinkedList", "LinkedHashSet", "Stream", "CopyOnWriteArrayList", "CopyOnWriteArraySet");
    private static final Set<String> BY_REFERENCE = Set.of("TreeMap", "TreeSet", "IdentityHashMap",
            "ConcurrentSkipListSet", "ConcurrentSkipListMap");
    private static final int MAX_STEPS = 16;

    private EqualityElements() {
    }

    public static Optional<Type> compared(MethodCallExpr operation) {
        Expression receiver = operation.getScope().orElse(null);
        if (receiver == null) {
            return Optional.empty();
        }
        if (operation.getNameAsString().equals("collect")) {
            if (operation.getArguments().size() != 1
                    || !new CollectorEquality(new LocalDefinitions(operation), true)
                    .comparesElements(operation.getArgument(0))) {
                return Optional.empty();
            }
        } else if (!operation.getArguments().isEmpty() || LazyPipeline.dormant(operation)) {
            return Optional.empty();
        }
        if (IterationBounds.atMostOne(receiver)) {
            return Optional.empty();
        }
        Expression current = receiver;
        for (int step = 0; step < MAX_STEPS; step++) {
            Expression value = LocalTypes.initialExpression(current);
            if (!(value instanceof MethodCallExpr call)) {
                break;
            }
            if (KEEP_TYPE.contains(call.getNameAsString()) && call.getScope().isPresent()) {
                current = call.getScope().orElseThrow();
                continue;
            }
            if ((call.getNameAsString().equals("stream") || call.getNameAsString().equals("parallelStream"))
                    && call.getArguments().isEmpty() && call.getScope().isPresent()) {
                return element(call.getScope().orElseThrow());
            }
            Optional<Type> factory = FactoryElements.of(value, 0);
            if (factory.isPresent()) {
                return factory;
            }
            break;
        }
        return LibraryTypes.declared(current).filter(type -> LocalTypes.typeName(type).equals("Stream"))
                .filter(type -> LibraryTypes.compatible(type, "java.util.stream.Stream"))
                .flatMap(type -> LibraryTypes.argument(type, 0));
    }

    public static Optional<Type> element(Expression source) {
        Optional<Type> declared = LibraryTypes.declared(source);
        if (declared.isPresent() && declared.get() instanceof ClassOrInterfaceType collection) {
            String name = collection.getNameAsString();
            if (SOURCES.contains(name) && LibraryTypes.compatible(collection, namespace(name) + name)) {
                return LibraryTypes.argument(collection, 0);
            }
        }
        Expression value = LocalTypes.initialExpression(source);
        if (value.isArrayCreationExpr()) {
            return Optional.of(value.asArrayCreationExpr().getElementType());
        }
        return FactoryElements.of(value, 0);
    }

    public static String namespace(String name) {
        if (name.equals("Stream")) {
            return "java.util.stream.";
        }
        return name.startsWith("CopyOnWrite") || name.startsWith("Concurrent") ? "java.util.concurrent." : "java.util.";
    }

    public static boolean hashesElements(ObjectCreationExpr creation) {
        String name = creation.getType().getNameAsString();
        return SETS.contains(name) && LibraryTypes.compatible(creation.getType(), namespace(name) + name);
    }

    public static boolean usesSetEquality(Expression collection) {
        Expression origin = LocalTypes.initialExpression(collection);
        if (origin instanceof ObjectCreationExpr creation) {
            return hashesElements(creation);
        }
        String type = LocalTypes.typeOf(collection).orElse("");
        return (type.equals("Set") || SETS.contains(type))
                && LibraryTypes.compatible(collection, type, namespace(type) + type) && !orderedOrIdentity(collection);
    }

    public static boolean orderedOrIdentity(Expression scope) {
        Expression origin = LocalTypes.initialExpression(scope);
        if (origin == scope && LocalTypes.findDeclaration(scope).orElse(null) instanceof VariableDeclarator member
                && member.getInitializer().isPresent() && !ConstantValues.isReassigned(member)) {
            origin = Nodes.unwrap(member.getInitializer().orElseThrow());
        }
        if (origin instanceof ObjectCreationExpr creation) {
            return BY_REFERENCE.contains(creation.getType().getNameAsString());
        }
        return origin instanceof MethodCallExpr && KeyEquality.of(origin, new LocalDefinitions(scope)) == KeyEquality.CUSTOM;
    }
}
