package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CollectionProperty;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PropertyStorage;

import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** Для оценки contains важна структура, в которой ищут, даже если снаружи виден только Collection. */
public final class MembershipSources {
    private static final int MAX_LINKS = 12;
    private static final Set<String> WRAPPERS = Set.of("unmodifiableList", "unmodifiableCollection", "synchronizedList",
            "synchronizedCollection", "checkedList", "checkedCollection", "unmodifiableMap", "synchronizedMap",
            "checkedMap", "unmodifiableSet", "synchronizedSet", "checkedSet", "unmodifiableSortedSet",
            "unmodifiableNavigableSet", "synchronizedSortedSet", "synchronizedNavigableSet");
    private static final Set<String> LINEAR = Set.of("ArrayDeque", "PriorityQueue", "ConcurrentLinkedQueue",
            "ConcurrentLinkedDeque", "CopyOnWriteArraySet", "LinkedBlockingQueue", "LinkedBlockingDeque",
            "ArrayBlockingQueue", "PriorityBlockingQueue", "LinkedTransferQueue", "DelayQueue");
    private static final Set<String> LINEAR_SIZE = Set.of("ConcurrentLinkedQueue", "ConcurrentLinkedDeque",
            "LinkedTransferQueue");
    private static final Set<String> QUEUE_INTERFACES = Set.of("Collection", "Queue", "Deque", "BlockingQueue",
            "TransferQueue");
    private static final Set<String> ARRAY_BACKED = Set.of("ArrayList", "Vector", "Stack");
    private final MembershipBounds bounds;
    private final MembershipIterations iterations;
    private final MembershipCallers callers;
    private final List<SourceFile> sources;
    private final Map<CompilationUnit, Path> paths = new IdentityHashMap<>();

    public MembershipSources(List<SourceFile> sources) {
        this(sources, 0);
    }

    public MembershipSources(List<SourceFile> sources, int targetJava) {
        this.sources = sources;
        this.bounds = new MembershipBounds(sources);
        this.iterations = new MembershipIterations(bounds, targetJava);
        this.callers = new MembershipCallers(sources, this, iterations);
    }

    /** Для Collection без реализации цену contains уточняем по фактическому аргументу. */
    public enum Access {
        SEARCH, VALUES, TRAVERSAL, ARRAY, BUFFER, SIZE, LINKED_POSITION, COPY_ON_WRITE, INSERT, SHIFT, REMOVE_VALUE;

        public boolean grows() {
            return this == COPY_ON_WRITE || this == INSERT;
        }

        public boolean writes() {
            return grows() || this == SHIFT || this == REMOVE_VALUE;
        }

        public boolean specificType() {
            return this == SIZE || this == LINKED_POSITION || writes();
        }

        public boolean arrayAssumption() {
            return this == INSERT || this == SHIFT;
        }
    }

    public record Origin(Node declaration, Access access, boolean linear, CollectionProperty property) {
        public Origin(Node declaration, Access access, boolean linear) {
            this(declaration, access, linear, null);
        }

        public Node anchor() {
            return property == null ? declaration : property.owner();
        }

        public boolean shared(Node usage, Node loop) {
            return property == null || PropertyStorage.repeated(property, usage, loop);
        }

        public Origin on(Node holder) {
            return property == null ? this : new Origin(declaration, access, linear, property.on(holder));
        }

        public Origin(Node declaration, Access access) {
            this(declaration, access, true);
        }

        public boolean mapValues() {
            return access == Access.VALUES;
        }
    }

    public record Repeated(Origin origin, Node loop, List<Expression> path) {
    }

    public Path fileOf(Node node, Path fallback) {
        if (paths.isEmpty()) {
            for (SourceFile source : sources) {
                paths.put(source.unit(), source.path());
            }
        }
        return node.findCompilationUnit().map(paths::get).orElse(fallback);
    }

    public Repeated repeated(MethodCallExpr call) {
        if (call.getScope().isEmpty() || call.getArguments().size() != 1) {
            return null;
        }
        Access access = call.getNameAsString().equals("containsValue") ? Access.VALUES : Access.SEARCH;
        return repeated(call, expression(call.getScope().orElseThrow(), access, call, 0));
    }

    public Repeated repeated(MethodReferenceExpr reference) {
        Access access = reference.getIdentifier().equals("containsValue") ? Access.VALUES : Access.SEARCH;
        return repeated(reference, access);
    }

    public Repeated repeated(MethodReferenceExpr reference, Access access) {
        return repeated(reference, referenceOrigin(reference, access));
    }

    public Origin referenceOrigin(MethodReferenceExpr reference, Access access) {
        Expression receiver = Nodes.unwrap(reference.getScope());
        Origin origin;
        if (receiver.isTypeExpr()) {
            String name = MethodReferences.receiverName(reference);
            Node declared = name.isEmpty() ? null : LocalTypes.findDeclaration(reference, name).orElse(null);
            origin = declaration(declared, access, reference, 0);
        } else {
            origin = expression(receiver, access, reference, 0);
        }
        return origin;
    }

    public List<Repeated> returned(Expression function, MethodDeclaration method, Expression search) {
        Origin origin;
        if (search instanceof MethodReferenceExpr reference) {
            origin = referenceOrigin(reference, reference.getIdentifier().equals("containsValue")
                    ? Access.VALUES : Access.SEARCH);
        } else if (search instanceof MethodCallExpr call && call.getScope().isPresent()
                && call.getArguments().size() == 1) {
            Access access = call.getNameAsString().equals("containsValue") ? Access.VALUES : Access.SEARCH;
            origin = expression(call.getScope().orElseThrow(), access, call, 0);
        } else {
            return List.of();
        }
        return origin == null ? List.of() : callers.returned(function, method, origin);
    }

    public SourceFile sourceOf(Node entry, SourceFile fallback) {
        CompilationUnit unit = entry.findCompilationUnit().orElse(null);
        return unit == fallback.unit() ? fallback : sources.stream()
                .filter(source -> source.unit() == unit).findFirst().orElse(fallback);
    }

    public Repeated repeated(Node usage, Origin origin) {
        return repeated(usage, origin, ignored -> true);
    }

    /** Проверка места использования должна видеть фактический тип и продолжение потока у вызывающего кода. */
    public Repeated repeated(Node usage, Origin origin, Predicate<Repeated> accepts) {
        if (origin == null || ConstantValues.isUnreachable(usage, null)) {
            return null;
        }
        Node loop = iterations.repeated(usage, origin.anchor());
        if (loop == null) {
            return callers.repeated(usage, origin, accepts);
        }
        if (!origin.shared(usage, loop)) {
            return null;
        }
        Repeated match = callers.inLoop(origin, loop);
        return match != null && accepts.test(match) ? match : null;
    }

    public boolean shortAssignment(Node anchor, MethodCallExpr call) {
        return bounds.shortAssignment(anchor, call);
    }

    public Origin expression(Expression input, Access access, Node search, int depth) {
        if (depth >= MAX_LINKS) {
            return null;
        }
        Expression current = Nodes.unwrap(input);
        if (access == Access.BUFFER) {
            Expression original = Snapshot.root(current);
            Node declared = LocalTypes.findDeclaration(original).orElse(null);
            return declared != null && LibraryTypes.matches(original, Set.of("StringBuilder", "StringBuffer"))
                    ? new Origin(declared, access) : null;
        }
        if (access == Access.ARRAY) {
            Node target = LocalTypes.aliasRoot(current).orElse(null);
            return target == null || bounds.smallArray(current) ? null : new Origin(target, access);
        }
        if (current instanceof MethodCallExpr call && isView(call)) {
            return view(call, access, search, depth + 1);
        }
        if (current.isMethodCallExpr() || current.isFieldAccessExpr()) {
            Origin property = property(current, access);
            if (property != null || current.isMethodCallExpr()) {
                return property;
            }
        }
        if (current.isCastExpr()) {
            return expression(current.asCastExpr().getExpression(), access, search, depth + 1);
        }
        return declaration(LocalTypes.findDeclaration(current).orElse(null), access, search, depth);
    }

    public static Origin property(Expression current, Access access) {
        if (access != Access.SEARCH && access != Access.TRAVERSAL && access != Access.VALUES) {
            return null;
        }
        CollectionProperty property = CollectionProperty.read(current);
        if (property == null) {
            return null;
        }
        Origin origin = typed(property.declaration(), property.type(), access);
        return origin != null && origin.linear() ? new Origin(origin.declaration(), access, true, property) : null;
    }

    public Origin declaration(Node target, Access access, Node search, int depth) {
        if (target instanceof Parameter parameter) {
            return typed(parameter, parameter.getType(), access);
        }
        if (!(target instanceof VariableDeclarator variable) || depth >= MAX_LINKS) {
            return null;
        }
        boolean stable = variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                ? field.isFinal() : !ConstantValues.isReassigned(variable);
        Expression initial = variable.getInitializer().map(Nodes::unwrap).orElse(null);
        if (initial == null || !stable || access == Access.BUFFER) {
            return typed(target, variable.getType(), access);
        }
        if (initial.isNameExpr() || initial.isFieldAccessExpr() || initial.isCastExpr()) {
            Origin source = expression(initial, access, search, depth + 1);
            if (source != null || LocalTypes.findDeclaration(initial).isPresent()) {
                return source;
            }
        }
        if (initial instanceof MethodCallExpr call && isView(call)) {
            if (access.writes() && call.getNameAsString().startsWith("unmodifiable")) {
                return null;
            }
            ObjectCreationExpr nested = wrappedCreation(call);
            if (nested != null) {
                return !access.grows() && bounds.smallCopy(variable, nested, search)
                        ? null : typed(variable, nested.getType(), access);
            }
            return view(call, access, search, depth + 1);
        }
        if (initial.isMethodCallExpr()) {
            Origin read = property(initial, access);
            if (read != null) {
                return read;
            }
        }
        if (LinearSources.isSmall(variable)
                || !access.grows() && bounds.smallCopy(variable, initial, search)) {
            return null;
        }
        if (initial instanceof ObjectCreationExpr copy && copy.getAnonymousClassBody().isEmpty()) {
            return typed(variable, copy.getType(), access);
        }
        return typed(target, variable.getType(), access);
    }

    public static Origin typed(Node target, Type type, Access access) {
        if (access == Access.BUFFER) {
            return LibraryTypes.compatible(type, "java.lang.StringBuilder") || LibraryTypes.compatible(type, "java.lang.StringBuffer")
                    ? new Origin(target, access) : null;
        }
        if (access == Access.VALUES) {
            return LinearSources.mapType(type) ? new Origin(target, access) : null;
        }
        if (access == Access.TRAVERSAL) {
            return LinearSources.collectionType(type) ? new Origin(target, access) : null;
        }
        if (access.specificType()) {
            if (matches(type, access)) {
                return new Origin(target, access);
            }
            if (target instanceof Parameter || target.getParentNode().orElse(null) instanceof FieldDeclaration) {
                return abstractType(type, access) ? new Origin(target, access, false) : null;
            }
            return null;
        }
        if (LinearSources.listType(type) || linearContainer(type)) {
            return new Origin(target, Access.SEARCH);
        }
        if (target instanceof Parameter || target.getParentNode().orElse(null) instanceof FieldDeclaration) {
            String name = LocalTypes.typeName(type);
            boolean unknown = name.equals("Collection") || name.equals("Set") || name.equals("Queue") || name.equals("Deque");
            if (unknown && LinearSources.collectionType(type)) {
                return new Origin(target, Access.SEARCH, false);
            }
        }
        return null;
    }

    /** У обёртки Collections цена операции совпадает с ценой у вложенного объекта. */
    public static ObjectCreationExpr wrappedCreation(Expression expression) {
        Expression current = Nodes.unwrap(expression);
        for (int step = 0; step < MAX_LINKS; step++) {
            if (current instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isEmpty()) {
                return creation;
            }
            if (!(current instanceof MethodCallExpr call) || call.getArguments().isEmpty()
                    || !WRAPPERS.contains(call.getNameAsString()) || !LibrarySymbols.on(call, "java.util.Collections")) {
                break;
            }
            current = Nodes.unwrap(call.getArgument(0));
        }
        return null;
    }

    public Origin actualArgument(Expression argument, Origin parameter, Expression site) {
        ObjectCreationExpr creation = wrappedCreation(argument);
        if (creation == null) {
            return expression(argument, parameter.access(), site, 0);
        }
        if (!parameter.access().grows() && (creation.getArguments().isEmpty()
                || creation.getArguments().size() == 1 && bounds.initiallySmall(creation.getArgument(0)))) {
            return null;
        }
        return typed(parameter.declaration(), creation.getType(), parameter.access());
    }

    public static boolean present(List<SourceFile> sources, Access access) {
        for (SourceFile source : sources) {
            for (ClassOrInterfaceType type : source.nodesOf(ClassOrInterfaceType.class)) {
                if (matches(type, access)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean abstractType(Type type, Access access) {
        return switch (access) {
            case SIZE -> LinearSources.libraryType(type, QUEUE_INTERFACES);
            case COPY_ON_WRITE -> LibraryTypes.compatible(type, "java.util.List")
                    || LibraryTypes.compatible(type, "java.util.Set") || LibraryTypes.compatible(type, "java.util.Collection");
            case REMOVE_VALUE -> LibraryTypes.compatible(type, "java.util.Collection");
            case LINKED_POSITION, SHIFT, INSERT -> LibraryTypes.compatible(type, "java.util.List");
            default -> false;
        };
    }

    public static boolean matches(Type type, Access access) {
        return switch (access) {
            case SIZE -> linearSize(type);
            case INSERT, SHIFT -> LinearSources.libraryType(type, ARRAY_BACKED);
            case REMOVE_VALUE -> LinearSources.listType(type) && !LibraryTypes.compatible(type,
                    "java.util.concurrent.CopyOnWriteArrayList");
            case LINKED_POSITION -> LibraryTypes.compatible(type, "java.util.LinkedList");
            case COPY_ON_WRITE -> LibraryTypes.compatible(type, "java.util.concurrent.CopyOnWriteArrayList")
                    || LibraryTypes.compatible(type, "java.util.concurrent.CopyOnWriteArraySet");
            default -> false;
        };
    }

    public static boolean linearSize(Type type) {
        return LinearSources.libraryType(type, LINEAR_SIZE);
    }

    public static boolean linearContainer(Type type) {
        String name = LocalTypes.typeName(type);
        String owner = name.equals("ArrayDeque") || name.equals("PriorityQueue")
                ? "java.util." : "java.util.concurrent.";
        return LINEAR.contains(name) && LibraryTypes.compatible(type, owner + name);
    }

    public static boolean arrayView(MethodCallExpr call) {
        if (call.getArguments().size() != 1) {
            return false;
        }
        return call.getNameAsString().equals("asList") && LibrarySymbols.on(call, "java.util.Arrays")
                || call.getNameAsString().equals("of") && LibrarySymbols.on(call, "java.util.List");
    }

    public static boolean isView(MethodCallExpr call) {
        String method = call.getNameAsString();
        return WRAPPERS.contains(method) || method.equals("values") || method.equals("keySet")
                || method.equals("entrySet") || method.equals("subList")
                || method.equals("reversed") || arrayView(call);
    }

    public Origin view(MethodCallExpr call, Access access, Node search, int depth) {
        String method = call.getNameAsString();
        if (access.writes() && method.startsWith("unmodifiable")) {
            return null;
        }
        if (WRAPPERS.contains(method) && !call.getArguments().isEmpty() && LibrarySymbols.on(call, "java.util.Collections")) {
            return expression(call.getArgument(0), access, search, depth);
        }
        if (access.specificType()) {
            return !access.arrayAssumption() && method.equals("reversed")
                    && call.getArguments().isEmpty() && call.getScope().isPresent()
                    ? expression(call.getScope().orElseThrow(), access, search, depth) : null;
        }
        if (access != Access.VALUES && arrayView(call)) {
            Expression array = LocalTypes.aliasReference(call.getArgument(0));
            Node target = LocalTypes.findDeclaration(array).orElse(null);
            boolean many = target != null && (target instanceof Parameter parameter && parameter.isVarArgs()
                    || LocalTypes.declaredType(target).orElse("").endsWith("[]"));
            return !many || bounds.smallArray(array) ? null : new Origin(target, Access.ARRAY);
        }
        if (call.getScope().isEmpty()) {
            return null;
        }
        Expression receiver = call.getScope().orElseThrow();
        if (call.getArguments().isEmpty() && (access != Access.VALUES && method.equals("values")
                || access == Access.TRAVERSAL && (method.equals("entrySet") || method.equals("keySet")))) {
            return expression(receiver, Access.VALUES, search, depth);
        }
        if (method.equals("reversed") && call.getArguments().isEmpty()) {
            return expression(receiver, access, search, depth);
        }
        if (access != Access.VALUES && method.equals("subList") && call.getArguments().size() == 2
                && !MembershipBounds.shortSlice(call)) {
            Origin source = expression(receiver, access, search, depth);
            if (source != null && !DisjointSlices.once(call, search, source.declaration())) {
                return source;
            }
        }
        return null;
    }
}
