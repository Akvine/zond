package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithType;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Первая точка использования equals у каждого конкретного объявления. Имена в разных пакетах не смешиваются. */
public final class EqualityComparisons {
    private static final Pattern HASH_COLLECTION = Pattern.compile(
            "(Hash|LinkedHash|ConcurrentHash|Concurrent|Immutable)?(Set|Map)|Multimap|Multiset");
    private static final Set<String> TEST_CALLS = Set.of("assertEquals", "assertNotEquals", "isEqualTo", "isNotEqualTo",
            "containsExactly", "containsExactlyInAnyOrder");
    private static final Set<String> COLLECTION_CALLS = Set.of(
            "contains", "containsKey", "containsValue", "indexOf", "lastIndexOf", "remove",
            "computeIfPresent", "put", "putIfAbsent", "get", "getOrDefault", "computeIfAbsent", "compute", "merge");
    private static final Set<String> MAP_CALLS = Set.of("computeIfPresent", "put", "putIfAbsent", "get", "getOrDefault",
            "computeIfAbsent", "compute", "merge", "containsKey", "containsValue");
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
            for (ObjectCreationExpr creation : file.nodesOf(ObjectCreationExpr.class)) {
                if (creation.getArguments().size() == 1 && EqualityElements.hashesElements(creation)) {
                    elements(file, creation, creation.getArgument(0));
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
                && variable.getInitializer().map(EqualityElements::orderedOrIdentity).orElse(false)) {
            return;
        }
        String action = name.endsWith("Map") || name.equals("Multimap")
                ? "Тип используется как ключ " + name : "Тип используется как элемент " + name;
        recordType(file, key, key, action);
    }

    private void recordType(SourceFile file, Node site, Type element, String action) {
        if (element instanceof ClassOrInterfaceType named && names.contains(named.getNameAsString())) {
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
            EqualityElements.compared(call).ifPresent(element -> recordType(file, call, element,
                    "Элементы сравниваются при устранении повторов"));
            return;
        }
        if (EqualityOperations.candidate(operation)) {
            EqualityOperations.inspect(call, value -> operand(file, call, value),
                    source -> elements(file, call, source));
        }
        if (operation.equals("add") || operation.equals("addAll")) {
            if (arity == 1 && call.getScope().filter(EqualityElements::usesSetEquality).isPresent()) {
                if (operation.equals("addAll")) {
                    elements(file, call, call.getArgument(0));
                } else {
                    operand(file, call, call.getArgument(0));
                }
            }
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
            if (!container(scope, type) || EqualityElements.orderedOrIdentity(scope)
                    || EqualityOperations.singletonSelf(scope, call.getArgument(0))) {
                return;
            }
            if (MAP_CALLS.contains(operation) && !type.endsWith("Map")) {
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

    private boolean container(Expression scope, String name) {
        if (!CONTAINERS.contains(name)) {
            return false;
        }
        String expected = (name.startsWith("Concurrent") ? "java.util.concurrent." : "java.util.") + name;
        return LibraryTypes.compatible(scope, name, expected);
    }

    private void elements(SourceFile file, Node site, Expression source) {
        EqualityElements.element(source).ifPresent(element ->
                recordType(file, site, element, "Элементы коллекции переданы в множество"));
    }

    private void operand(SourceFile file, MethodCallExpr call, Expression input) {
        String action = "Объект передан в сравнение " + call.getNameAsString() + "()";
        if (input.isTypeExpr()) {
            String name = input.asTypeExpr().getType().asString();
            if (LocalTypes.findDeclaration(input, name).orElse(null) instanceof NodeWithType<?, ?> declaration) {
                recordType(file, call, declaration.getType(), action);
            }
            return;
        }
        Expression expression = LocalTypes.aliasReference(input);
        String simple = LocalTypes.typeOf(expression).filter(names::contains).orElse(null);
        if (simple == null) {
            return;
        }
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
