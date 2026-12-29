package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Lombok;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;
import ru.akvine.zond.rules.support.privacy.RenderShape.Kind;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ru.akvine.zond.rules.support.privacy.RenderShape.UNKNOWN;

/** Связывает записанные и выведенные типы с полями проекта и контейнерами JDK. */
public final class RenderShapes {
    private static final Set<String> SEQUENCES = Set.of("Collection", "List", "Set", "Queue", "Deque",
            "SortedSet", "NavigableSet", "ArrayList", "LinkedList", "ArrayDeque", "HashSet", "LinkedHashSet",
            "TreeSet", "Vector", "Stack", "PriorityQueue", "EnumSet", "SequencedCollection", "SequencedSet");
    private static final Set<String> MAPS = Set.of("Map", "SortedMap", "NavigableMap", "HashMap", "TreeMap",
            "LinkedHashMap", "EnumMap", "WeakHashMap", "IdentityHashMap", "Hashtable", "SequencedMap");
    private static final Set<String> CONCURRENT = Set.of("ConcurrentMap", "ConcurrentHashMap", "ConcurrentSkipListMap",
            "ConcurrentLinkedQueue", "ConcurrentLinkedDeque", "CopyOnWriteArrayList", "CopyOnWriteArraySet",
            "ConcurrentSkipListSet", "BlockingQueue", "LinkedBlockingQueue", "ArrayBlockingQueue");
    private static final int MAX_NODES = 48;
    private static final int MAX_DEPTH = 8;
    private static final int MAX_ARGUMENTS = 12;
    private int remaining = MAX_NODES;

    public static RenderShape of(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        Type written = value.isObjectCreationExpr() ? value.asObjectCreationExpr().getType()
                : value.isCastExpr() ? value.asCastExpr().getType()
                : LibraryTypes.declared(value).orElse(null);
        if (written != null && !written.isUnknownType() && !written.isVarType()) {
            RenderShape shape = of(written, Map.of());
            if (shape.kind() != Kind.UNKNOWN || !written.isClassOrInterfaceType()) {
                return shape;
            }
            if (!Lombok.isVal(written)) {
                return UNKNOWN;
            }
        }
        try {
            ResolvedType result = Types.resolve(value).orElse(null);
            if (result != null) {
                RenderShape shape = new RenderShapes().resolved(result, 0);
                if (shape != UNKNOWN) {
                    return shape;
                }
            }
        } catch (RuntimeException | StackOverflowError ignored) {
            // Незавершённая сигнатура не мешает использовать тип из исходников.
        }
        if (value instanceof MethodCallExpr call) {
            Type declared = DiagnosticMethods.target(call).map(MethodDeclaration::getType).orElse(null);
            if (declared != null) {
                return of(declared, Map.of());
            }
        }
        return DiagnosticMethods.owner(value).map(RenderShape::model).orElse(UNKNOWN);
    }

    public static RenderShape of(Type type, Map<String, RenderShape> bindings) {
        return new RenderShapes().written(type, bindings, 0);
    }

    public RenderShape written(Type type, Map<String, RenderShape> bindings, int depth) {
        if (depth > MAX_DEPTH || remaining-- <= 0) {
            return UNKNOWN;
        }
        if (type.isArrayType()) {
            return RenderShape.array(written(type.asArrayType().getComponentType(), bindings, depth + 1));
        }
        if (type.isWildcardType()) {
            return type.asWildcardType().getExtendedType()
                    .map(bound -> written(bound, bindings, depth + 1)).orElse(UNKNOWN);
        }
        if (!(type instanceof ClassOrInterfaceType named)) {
            return UNKNOWN;
        }
        String name = named.getNameWithScope();
        RenderShape parameter = bindings.get(name);
        if (parameter != null) {
            return parameter;
        }
        TypeDeclaration<?> declaration = ProjectDeclarations.of(type).find(name, type).orElse(null);
        Kind kind = declaration == null ? writtenContainer(named) : Kind.MODEL;
        if (kind == Kind.UNKNOWN) {
            return UNKNOWN;
        }
        List<RenderShape> arguments = new ArrayList<>();
        if (named.getTypeArguments().isPresent() && named.getTypeArguments().get().size() <= MAX_ARGUMENTS) {
            for (Type argument : named.getTypeArguments().get()) {
                arguments.add(written(argument, bindings, depth + 1));
            }
        }
        return new RenderShape(kind, declaration, arguments);
    }

    public RenderShape resolved(ResolvedType type, int depth) {
        if (depth > MAX_DEPTH || remaining-- <= 0) {
            return UNKNOWN;
        }
        if (type.isArray()) {
            return RenderShape.array(resolved(type.asArrayType().getComponentType(), depth + 1));
        }
        if (type.isWildcard() && type.asWildcard().isExtends()) {
            return resolved(type.asWildcard().getBoundedType(), depth + 1);
        }
        if (!type.isReferenceType()) {
            return UNKNOWN;
        }
        ResolvedReferenceType reference = type.asReferenceType();
        TypeDeclaration<?> declaration = Types.projectType(type).orElse(null);
        Kind kind = declaration == null ? container(reference.getQualifiedName()) : Kind.MODEL;
        if (kind == Kind.UNKNOWN) {
            return UNKNOWN;
        }
        List<ResolvedType> types = reference.typeParametersValues();
        if (types.size() > MAX_ARGUMENTS) {
            return UNKNOWN;
        }
        List<RenderShape> arguments = new ArrayList<>(types.size());
        for (ResolvedType element : types) {
            arguments.add(resolved(element, depth + 1));
        }
        return new RenderShape(kind, declaration, arguments);
    }

    public static Kind writtenContainer(ClassOrInterfaceType type) {
        String name = type.getNameAsString();
        String full = qualified(name);
        if (full == null || !LibraryTypes.compatible(type, full)) {
            return Kind.UNKNOWN;
        }
        return container(full);
    }

    public static String qualified(String name) {
        if (MAPS.contains(name) || SEQUENCES.contains(name) || name.equals("Optional")) {
            return "java.util." + name;
        }
        if (CONCURRENT.contains(name)) {
            return "java.util.concurrent." + name;
        }
        return null;
    }

    public static Kind container(String qualified) {
        String name = qualified.substring(qualified.lastIndexOf('.') + 1);
        if (!qualified.equals(qualified(name))) {
            return Kind.UNKNOWN;
        }
        if (name.equals("Optional")) {
            return Kind.OPTIONAL;
        }
        return name.endsWith("Map") || MAPS.contains(name) ? Kind.MAP : Kind.ELEMENTS;
    }
}
