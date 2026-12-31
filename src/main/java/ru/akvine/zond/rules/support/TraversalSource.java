package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;

import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.List;
import java.util.Set;

/** Свойства источника стандартного Stream до конкретной операции. У фильтра размер теряется. */
public record TraversalSource(boolean sized, boolean parallel) {
    private static final Set<String> SIZED = Set.of("HashSet", "LinkedHashSet", "TreeSet", "ArrayDeque",
            "PriorityQueue", "CopyOnWriteArraySet", "EnumSet");
    private static final Set<String> SIZED_MAPS = Set.of("HashMap", "LinkedHashMap", "TreeMap", "WeakHashMap",
            "IdentityHashMap", "EnumMap");
    private static final Set<String> WRAPPERS = Set.of("unmodifiableList", "unmodifiableCollection", "unmodifiableSet",
            "checkedList", "synchronizedList", "synchronizedSet", "synchronizedCollection", "checkedCollection");
    private static final Set<String> MAP_WRAPPERS = Set.of("unmodifiableMap", "synchronizedMap", "checkedMap",
            "unmodifiableSortedMap", "synchronizedSortedMap", "unmodifiableNavigableMap", "synchronizedNavigableMap");
    private static final Set<String> MAP_VIEWS = Set.of("entrySet", "keySet", "values");
    private static final Set<String> FACTORIES = Set.of("of", "empty", "ofNullable", "range", "rangeClosed");
    private static final Set<String> CHANGES_SIZE = Set.of("filter", "takeWhile", "dropWhile", "distinct", "flatMap",
            "flatMapToInt", "flatMapToLong", "flatMapToDouble", "mapMulti", "mapMultiToInt", "mapMultiToLong",
            "mapMultiToDouble");
    private static final Set<String> STREAMS = Set.of("Stream", "IntStream", "LongStream", "DoubleStream");

    public static boolean stage(String name) {
        return StreamCountTraversal.preserves(name) || CHANGES_SIZE.contains(name);
    }

    /** Последний вызов parallel/sequential определяет режим всей цепочки. */
    public static TraversalSource before(MethodCallExpr operation, Boolean parallel, int targetJava) {
        Expression receiver = operation.getScope().orElse(null);
        boolean sized = true;
        for (int step = 0; receiver != null && step < 32; step++) {
            Expression source = LocalTypes.initialExpression(receiver);
            if (!(source instanceof MethodCallExpr call)) {
                break;
            }
            String name = call.getNameAsString();
            if (!stage(name)) {
                TraversalSource root = origin(call);
                if (root == null) {
                    break;
                }
                return new TraversalSource(sized && root.sized(), parallel != null ? parallel : root.parallel());
            }
            if (parallel == null && (name.equals("parallel") || name.equals("sequential"))) {
                parallel = name.equals("parallel");
            }
            sized &= keepsSize(name, targetJava);
            receiver = call.getScope().orElse(null);
        }
        return null;
    }

    public static boolean keepsSize(String name, int targetJava) {
        if (targetJava > 0 && targetJava < 17 && (name.equals("skip") || name.equals("limit"))) {
            return false;
        }
        return StreamCountTraversal.preserves(name);
    }

    public static TraversalSource origin(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (name.equals("stream") || name.equals("parallelStream")) {
            if (name.equals("stream") && !call.getArguments().isEmpty()
                    && LibrarySymbols.on(call, "java.util.Arrays")) {
                return new TraversalSource(true, false);
            }
            return call.getArguments().isEmpty() && call.getScope().isPresent()
                    ? collection(call.getScope().get(), name.equals("parallelStream")) : null;
        }
        if (!FACTORIES.contains(name) && !name.equals("iterate") && !name.equals("generate")) {
            return null;
        }
        for (String type : STREAMS) {
            if (LibrarySymbols.on(call, "java.util.stream." + type)) {
                boolean wide = type.equals("LongStream") && name.startsWith("range")
                        && IterationBounds.upperBound(call, 4) < 0;
                return new TraversalSource(FACTORIES.contains(name) && !wide, false);
            }
        }
        return null;
    }

    public static TraversalSource collection(Expression source, boolean parallel) {
        Expression current = source;
        for (int step = 0; step < 12; step++) {
            Expression base = LocalTypes.initialExpression(current);
            if (base instanceof MethodCallExpr call) {
                String name = call.getNameAsString();
                if ((name.equals("getResultList") || name.equals("list")) && DatabaseExecution.executes(call)) {
                    return new TraversalSource(true, parallel);
                }
                if (WRAPPERS.contains(name) && !call.getArguments().isEmpty()
                        && LibrarySymbols.on(call, "java.util.Collections")) {
                    current = call.getArgument(0);
                    continue;
                }
                if (MAP_VIEWS.contains(name) && call.getArguments().isEmpty() && call.getScope().isPresent()) {
                    Expression owner = mapOwner(call.getScope().orElseThrow());
                    Type type = runtimeType(owner, LocalTypes.initialExpression(owner));
                    if (type != null && LinearSources.mapType(type)) {
                        return new TraversalSource(sized(type), parallel);
                    }
                }
                if ((name.equals("reversed") || name.equals("subList"))
                        && call.getScope().filter(LinearSources::isList).isPresent()) {
                    return new TraversalSource(true, parallel);
                }
                if (LibrarySymbols.on(call, "java.util.List") || LibrarySymbols.on(call, "java.util.Set")
                        || name.equals("asList") && LibrarySymbols.on(call, "java.util.Arrays")) {
                    return new TraversalSource(true, parallel);
                }
            }
            Type type = runtimeType(current, base);
            if (type == null && base instanceof MethodCallExpr call) {
                type = returnType(call);
            }
            return type != null && LinearSources.collectionType(type)
                    ? new TraversalSource(sized(type), parallel) : null;
        }
        return null;
    }

    /** Для repo.find(...).stream() тип коллекции находится в контракте метода репозитория. */
    public static Type returnType(MethodCallExpr call) {
        MethodDeclaration resolved = Types.declaration(call).orElse(null);
        if (resolved != null) {
            return resolved.getType();
        }
        Expression scope = call.getScope().orElse(null);
        TypeDeclaration<?> declaration;
        if (scope == null || scope.isThisExpr()) {
            declaration = call.findAncestor(TypeDeclaration.class).orElse(null);
        } else {
            Type owner = LibraryTypes.declared(scope).orElse(null);
            if (owner == null || !owner.isClassOrInterfaceType()) {
                return null;
            }
            declaration = ProjectDeclarations.of(owner).find(owner.asClassOrInterfaceType().getNameWithScope(), owner)
                    .orElse(null);
        }
        if (declaration == null) {
            return null;
        }
        if (scope != null && call.getArguments().isEmpty()) {
            Node component = CollectionProperty.direct(declaration, call);
            if (component != null) {
                return CollectionProperty.type(component);
            }
        }
        List<MethodDeclaration> candidates = declaration.getMethodsByName(call.getNameAsString()).stream()
                .filter(method -> method.getParameters().size() == call.getArguments().size()).toList();
        return candidates.size() == 1 ? candidates.getFirst().getType() : null;
    }

    public static Expression mapOwner(Expression expression) {
        Expression current = Nodes.unwrap(expression);
        for (int step = 0; step < 12; step++) {
            Expression initial = LocalTypes.initialExpression(current);
            if (!(initial instanceof MethodCallExpr call) || !MAP_WRAPPERS.contains(call.getNameAsString())
                    || call.getArguments().isEmpty() || !LibrarySymbols.on(call, "java.util.Collections")) {
                break;
            }
            current = Nodes.unwrap(call.getArgument(0));
        }
        return current;
    }

    public static Type runtimeType(Expression source, Expression base) {
        if (base.isObjectCreationExpr() && base.asObjectCreationExpr().getAnonymousClassBody().isEmpty()) {
            return base.asObjectCreationExpr().getType();
        }
        // Map<K,V> view = hashMap. Статический тип view потерял признак SIZED исходной карты.
        return LibraryTypes.declared(LocalTypes.aliasReference(source))
                .or(() -> LibraryTypes.declared(source)).orElse(null);
    }

    /** На границе метода Set и Map могут оказаться как обычными, так и конкурентными коллекциями. */
    public static boolean sized(Node declaration) {
        if (declaration instanceof Parameter parameter) {
            return sized(parameter.getType());
        }
        if (declaration instanceof VariableDeclarator variable) {
            Expression initial = variable.getInitializer().map(Nodes::unwrap).orElse(null);
            if (initial != null && initial.isObjectCreationExpr() && !ConstantValues.isReassigned(variable)
                    && initial.asObjectCreationExpr().getAnonymousClassBody().isEmpty()) {
                return sized(initial.asObjectCreationExpr().getType());
            }
            return sized(variable.getType());
        }
        return false;
    }

    public static boolean sized(Type type) {
        return type.isArrayType() || LinearSources.listType(type) || LinearSources.libraryType(type, SIZED)
                || LinearSources.libraryType(type, SIZED_MAPS);
    }
}
