package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Для массовых операций различаем цену поиска и сторону, которую реализация выбирает для contains. */
public final class BulkCollections {
    private static final Set<String> WRAPPERS = Set.of("unmodifiableList", "unmodifiableSet", "unmodifiableCollection",
            "synchronizedList", "synchronizedSet", "synchronizedCollection", "checkedList", "checkedSet");
    private static final Set<String> SETS = Set.of("Set", "TreeSet", "HashSet", "LinkedHashSet", "SortedSet",
            "NavigableSet", "EnumSet", "ConcurrentSkipListSet");
    private final MembershipBounds bounds;

    public BulkCollections(List<SourceFile> sources) {
        this.bounds = new MembershipBounds(sources);
    }

    public enum Kind {
        SMALL, LINEAR, LINEAR_SET, SET, OTHER, UNKNOWN;

        public boolean linear() {
            return this == LINEAR || this == LINEAR_SET;
        }

        public boolean many() {
            return this != SMALL && this != UNKNOWN;
        }
    }

    public Kind kind(Expression input, MethodCallExpr use, int depth) {
        if (depth > 12) {
            return Kind.UNKNOWN;
        }
        Expression current = Nodes.unwrap(input);
        if (IterationBounds.isSmallSource(current) || depth == 0 && GuardedSize.smallSource(current, use)) {
            return Kind.SMALL;
        }
        if (current instanceof MethodCallExpr call) {
            return factory(call, use, depth);
        }
        if (current instanceof ObjectCreationExpr object) {
            if (object.getArguments().isEmpty() || object.getArguments().size() == 1
                    && IterationBounds.isSmallSource(object.getArgument(0))) {
                return Kind.SMALL;
            }
            return object.getAnonymousClassBody().isEmpty() ? type(object.getType()) : Kind.UNKNOWN;
        }
        Node declared = LocalTypes.findDeclaration(current).orElse(null);
        if (declared instanceof VariableDeclarator local && local.getInitializer().isPresent() && stable(local)) {
            Expression initial = Nodes.unwrap(local.getInitializer().orElseThrow());
            if (bounds.smallCopy(local, initial, use)) {
                return Kind.SMALL;
            }
            if (initial instanceof ObjectCreationExpr object && object.getAnonymousClassBody().isEmpty()) {
                return type(object.getType());
            }
            Kind actual = kind(initial, use, depth + 1);
            if (actual != Kind.UNKNOWN) {
                return actual;
            }
        }
        return LibraryTypes.declarationType(declared).map(BulkCollections::type).orElse(Kind.UNKNOWN);
    }

    public static boolean stable(VariableDeclarator local) {
        return local.getParentNode().orElse(null) instanceof FieldDeclaration field
                ? field.isFinal() : !ConstantValues.isReassigned(local);
    }

    public static Kind type(Type type) {
        String name = LocalTypes.typeName(type);
        if (name.equals("CopyOnWriteArraySet") && LibraryTypes.compatible(type, "java.util.concurrent.CopyOnWriteArraySet")) {
            return Kind.LINEAR_SET;
        }
        if (LinearSources.listType(type) || MembershipSources.linearContainer(type)) {
            return Kind.LINEAR;
        }
        if (!LinearSources.collectionType(type)) {
            return Kind.UNKNOWN;
        }
        return SETS.contains(name) ? Kind.SET : Kind.OTHER;
    }

    public Kind factory(MethodCallExpr call, MethodCallExpr use, int depth) {
        String method = call.getNameAsString();
        Expression receiver = call.getScope().orElse(null);
        if (WRAPPERS.contains(method) && !call.getArguments().isEmpty() && LibrarySymbols.on(call, "java.util.Collections")) {
            return kind(call.getArgument(0), use, depth + 1);
        }
        if (receiver != null && (method.equals("subList") && call.getArguments().size() == 2
                || method.equals("reversed") && call.getArguments().isEmpty())) {
            return kind(receiver, use, depth + 1);
        }
        if (LinearSources.mapView(call)) {
            return method.equals("values") ? Kind.LINEAR : Kind.SET;
        }
        if (method.equals("asList") && LibrarySymbols.on(call, "java.util.Arrays")
                || method.equals("of") && LibrarySymbols.on(call, "java.util.List")) {
            if (call.getArguments().size() == 1 && (bounds.smallArray(call.getArgument(0))
                    || LibraryTypes.declared(call.getArgument(0)).filter(Type::isArrayType)
                    .filter(type -> type.asArrayType().getComponentType().isPrimitiveType()).isPresent())) {
                return Kind.SMALL;
            }
            return Kind.LINEAR;
        }
        if (method.equals("copyOf") && call.getArguments().size() == 1) {
            if (IterationBounds.isSmallSource(call.getArgument(0))) {
                return Kind.SMALL;
            }
            if (LibrarySymbols.on(call, "java.util.List")) {
                return Kind.LINEAR;
            }
            if (LibrarySymbols.on(call, "java.util.Set")) {
                return Kind.SET;
            }
        }
        if (receiver != null && method.equals("toList") && IterationBounds.isStream(receiver)) {
            return Kind.LINEAR;
        }
        if (receiver != null && method.equals("collect") && call.getArguments().size() == 1
                && Nodes.unwrap(call.getArgument(0)) instanceof MethodCallExpr collector
                && LibrarySymbols.on(collector, "java.util.stream.Collectors") && IterationBounds.isStream(receiver)) {
            return switch (collector.getNameAsString()) {
                case "toList", "toUnmodifiableList" -> IterationBounds.isSmallSource(receiver) ? Kind.SMALL : Kind.LINEAR;
                case "toSet", "toUnmodifiableSet" -> Kind.SET;
                default -> Kind.UNKNOWN;
            };
        }
        return Kind.UNKNOWN;
    }
}
