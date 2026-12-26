package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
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
import java.util.Set;
import java.util.regex.Pattern;

/** Первая точка использования equals у каждого конкретного объявления. Имена в разных пакетах не смешиваются. */
public final class EqualityComparisons {
    private static final Pattern HASH_COLLECTION = Pattern.compile(
            "(Hash|LinkedHash|ConcurrentHash|Concurrent|Immutable)?(Set|Map)|Multimap|Multiset");
    private static final Set<String> TEST_CALLS = Set.of("assertEquals", "assertNotEquals", "isEqualTo", "isNotEqualTo",
            "containsExactly", "containsExactlyInAnyOrder");
    private static final Set<String> COLLECTION_CALLS = Set.of(
            "contains", "containsKey", "containsValue", "indexOf", "lastIndexOf", "remove");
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
        String action = name.endsWith("Map") || name.equals("Multimap")
                ? "Тип используется как ключ " + name : "Тип используется как элемент " + name;
        classes.resolve(key).ifPresent(type -> record(type, file, key, action));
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
        if (operation.equals("equals")) {
            call.getScope().ifPresent(receiver -> operand(file, call, receiver));
        } else if (COLLECTION_CALLS.contains(operation)) {
            if (call.getScope().isEmpty()
                    || LocalTypes.typeOf(call.getScope().get()).filter(CONTAINERS::contains).isEmpty()) {
                return;
            }
        } else if (!TEST_CALLS.contains(operation)) {
            return;
        }
        for (Expression argument : call.getArguments()) {
            operand(file, call, argument);
        }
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
