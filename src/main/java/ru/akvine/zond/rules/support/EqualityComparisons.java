package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Первая точка использования equals у каждого конкретного объявления. Имена в разных пакетах не смешиваются. */
public final class EqualityComparisons {
    private static final Pattern HASH_COLLECTION = Pattern.compile(
            "(Hash|LinkedHash|ConcurrentHash|Concurrent|Immutable)?(Set|Map)|Multimap|Multiset");
    private static final Set<String> TEST_CALLS = Set.of("assertEquals", "assertNotEquals", "isEqualTo", "isNotEqualTo",
            "containsExactly", "containsExactlyInAnyOrder");
    private static final Set<String> COLLECTION_CALLS = Set.of(
            "contains", "containsKey", "containsValue", "indexOf", "lastIndexOf", "remove", "add",
            "put", "putIfAbsent", "get", "getOrDefault", "computeIfAbsent", "compute", "merge");
    private static final Set<String> MAP_CALLS = Set.of("put", "putIfAbsent", "get", "getOrDefault",
            "computeIfAbsent", "compute", "merge", "containsKey", "containsValue");
    private static final Set<String> ORDERED_OR_IDENTITY = Set.of("TreeMap", "TreeSet", "IdentityHashMap",
            "ConcurrentSkipListSet", "ConcurrentSkipListMap");
    private static final Set<String> KEEP_TYPE = Set.of("filter", "peek", "limit", "skip", "sorted", "sequential",
            "parallel", "unordered", "takeWhile", "dropWhile");
    private static final Set<String> STREAM = Set.of("stream", "parallelStream");
    private static final Set<String> SET_COLLECTORS = Set.of("toSet", "toUnmodifiableSet");
    private static final Set<String> CONTAINERS = Set.of("Collection", "Map", "Set", "List", "Queue", "Deque",
            "HashMap", "HashSet", "ArrayList", "LinkedList", "LinkedHashMap", "LinkedHashSet", "ConcurrentHashMap");

    private final ProjectClasses classes;
    private final Set<String> names;
    private final Map<ClassOrInterfaceDeclaration, Violation.Step> usages = new IdentityHashMap<>();

    public EqualityComparisons(ProjectClasses classes, Set<String> names) {
        this.classes = classes;
        this.names = names;
    }

    public void index(List<SourceFile> files) {
        if (names.isEmpty()) {
            return;
        }
        for (SourceFile file : files) {
            for (ClassOrInterfaceType collection : file.nodesOf(ClassOrInterfaceType.class)) {
                if (collection.getTypeArguments().isPresent() && !collection.getTypeArguments().get().isEmpty()) {
                    collection(file, collection, collection.getTypeArguments().get().get(0));
                }
            }
            for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
                comparison(file, call);
            }
        }
    }

    public Violation.Step firstUse(ClassOrInterfaceDeclaration type) {
        return usages.get(type);
    }

    private void collection(SourceFile file, ClassOrInterfaceType collection, Type first) {
        if (!(first instanceof ClassOrInterfaceType key) || !names.contains(key.getNameAsString())) {
            return;
        }
        String name = collection.getNameAsString();
        if (!HASH_COLLECTION.matcher(name).matches() || classes.resolve(collection).isPresent()
                || !isHashCollection(collection)) {
            return;
        }
        if (collection.getParentNode().orElse(null) instanceof VariableDeclarator variable
                && orderedOrIdentity(variable)) {
            return;
        }
        String action = name.endsWith("Map") || name.equals("Multimap")
                ? "Тип используется как ключ " + name : "Тип используется как элемент " + name;
        recordType(file, key, key, action);
    }

    private void recordType(SourceFile file, Node site, Type element, String action) {
        if (element instanceof ClassOrInterfaceType named) {
            classes.resolve(named).ifPresent(type -> record(type, file, site, action));
        }
    }

    private boolean isHashCollection(ClassOrInterfaceType collection) {
        if (collection.getScope().isPresent()) {
            return library(collection.getNameWithScope());
        }
        return collection.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .noneMatch(item -> !item.isAsterisk() && item.getName().getIdentifier().equals(collection.getNameAsString())
                        && !library(item.getNameAsString()));
    }

    private boolean library(String name) {
        return name.startsWith("java.util.") || name.startsWith("com.google.common.collect.");
    }

    private void comparison(SourceFile file, MethodCallExpr call) {
        String operation = call.getNameAsString();
        int arity = call.getArguments().size();
        if (operation.equals("distinct") || operation.equals("collect")) {
            comparedElements(call).ifPresent(element -> recordType(file, call, element,
                    "Элементы сравниваются при устранении повторов"));
            return;
        }
        if (operation.equals("equals") || operation.equals("equal")) {
            if (MethodCalls.isObjectsEquality(call)) {
                compare(file, call, call.getArgument(0), call.getArgument(1));
            } else if (operation.equals("equals") && arity == 1 && call.getScope().isPresent()) {
                compare(file, call, call.getScope().get(), call.getArgument(0));
            }
            return;
        }
        if (COLLECTION_CALLS.contains(operation)) {
            if (arity == 0 || call.getScope().isEmpty()) {
                return;
            }
            Expression scope = call.getScope().get();
            String type = LocalTypes.typeOf(scope).orElse("");
            if (!container(scope, type) || orderedOrIdentity(scope)) {
                return;
            }
            if (MAP_CALLS.contains(operation) && !type.endsWith("Map")
                    || operation.equals("add") && !type.endsWith("Set")) {
                return;
            }
            operand(file, call, call.getArgument(0));
            return;
        }
        if (TEST_CALLS.contains(operation) && (TestClasses.isInside(call) || ExecutionSources.test(file))) {
            for (Expression argument : call.getArguments()) {
                operand(file, call, argument);
            }
        }
    }

    private void compare(SourceFile file, MethodCallExpr call, Expression left, Expression right) {
        if (Nodes.unwrap(left).isNullLiteralExpr() || Nodes.unwrap(right).isNullLiteralExpr()
                || left.isNameExpr() && right.isNameExpr() && left.asNameExpr().getNameAsString()
                .equals(right.asNameExpr().getNameAsString())) {
            return;
        }
        operand(file, call, left);
        operand(file, call, right);
    }

    private boolean orderedOrIdentity(Expression scope) {
        if (LocalTypes.findDeclaration(scope).orElse(null) instanceof VariableDeclarator variable) {
            return orderedOrIdentity(variable);
        }
        return false;
    }

    private boolean orderedOrIdentity(VariableDeclarator variable) {
        return variable.getInitializer().map(Nodes::unwrap).filter(Expression::isObjectCreationExpr)
                .map(value -> value.asObjectCreationExpr().getType().getNameAsString())
                .filter(ORDERED_OR_IDENTITY::contains).isPresent();
    }

    private boolean container(Expression scope, String name) {
        if (!CONTAINERS.contains(name)) {
            return false;
        }
        String expected = (name.startsWith("Concurrent") ? "java.util.concurrent." : "java.util.") + name;
        return LibraryTypes.compatible(scope, name, expected);
    }

    private Optional<Type> comparedElements(MethodCallExpr call) {
        if (call.getNameAsString().equals("collect")) {
            if (call.getArguments().size() != 1 || !(call.getArgument(0) instanceof MethodCallExpr collector)
                    || !SET_COLLECTORS.contains(collector.getNameAsString())
                    || !MethodCalls.isStaticCallOn(collector, "java.util.stream.Collectors")) {
                return Optional.empty();
            }
        } else if (!call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        Expression current = call.getScope().orElse(null);
        while (current instanceof MethodCallExpr operation && KEEP_TYPE.contains(operation.getNameAsString())) {
            current = operation.getScope().orElse(null);
        }
        if (!(current instanceof MethodCallExpr stream) || !STREAM.contains(stream.getNameAsString())
                || stream.getScope().isEmpty() || !stream.getArguments().isEmpty()) {
            return Optional.empty();
        }
        Expression source = stream.getScope().get();
        Optional<Type> element = LibraryTypes.declared(source).flatMap(type -> LibraryTypes.argument(type, 0));
        if (element.isEmpty() || !(element.get() instanceof ClassOrInterfaceType named)
                || !names.contains(named.getNameAsString())) {
            return Optional.empty();
        }
        return container(source, LocalTypes.typeOf(source).orElse("")) ? element : Optional.empty();
    }

    private void operand(SourceFile file, MethodCallExpr call, Expression expression) {
        String simple = LocalTypes.typeOf(expression).filter(names::contains).orElse(null);
        if (simple == null) {
            return;
        }
        String action = "Объект передан в сравнение " + call.getNameAsString() + "()";
        Type written = expression.isObjectCreationExpr() ? expression.asObjectCreationExpr().getType()
                : LibraryTypes.declared(expression).orElse(null);
        if (written instanceof ClassOrInterfaceType declared) {
            classes.resolve(declared).ifPresent(type -> record(type, file, call, action));
            return;
        }
        Types.projectType(expression).or(() -> ProjectDeclarations.of(expression).find(simple, expression))
                .filter(ClassOrInterfaceDeclaration.class::isInstance)
                .map(ClassOrInterfaceDeclaration.class::cast)
                .ifPresent(type -> record(type, file, call, action));
    }

    private void record(ClassOrInterfaceDeclaration type, SourceFile file, Node site, String action) {
        usages.computeIfAbsent(type, ignored -> new Violation.Step(file.path(),
                site.getBegin().map(position -> position.line).orElse(1), action, 0));
    }
}
