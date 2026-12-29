package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Возвращается от лямбды к источнику, пока операции передают далее тот же элемент. */
public record StreamSelection(Type element, List<Condition> conditions, boolean excludesNull) {
    private static final int MAX_STEPS = 16;
    private static final Set<String> CONSUMERS = Set.of("forEach", "forEachOrdered", "map", "mapToInt",
            "mapToLong", "mapToDouble", "flatMap", "flatMapToInt", "flatMapToLong", "flatMapToDouble",
            "anyMatch", "allMatch", "noneMatch", "filter", "peek", "takeWhile", "dropWhile");
    private static final Set<String> PASS_THROUGH = Set.of("skip", "limit", "sorted", "distinct", "sequential",
            "parallel", "unordered", "dropWhile", "peek");
    private static final Set<String> COLLECTIONS = Set.of("Collection", "List", "Set", "SortedSet", "ArrayList",
            "LinkedList", "TreeSet", "HashSet", "LinkedHashSet", "Queue", "Deque", "ArrayDeque", "Vector");
    private static final Set<String> STREAM = Set.of("Stream");

    public record Condition(Expression predicate, boolean truth) {
    }

    public static StreamSelection before(LambdaExpr lambda) {
        if (!(lambda.getParentNode().orElse(null) instanceof MethodCallExpr use)
                || use.getArguments().size() != 1 || !CONSUMERS.contains(use.getNameAsString())
                || use.getScope().isEmpty()) {
            return null;
        }
        Expression current = Nodes.unwrap(use.getScope().get());
        if (!(current instanceof MethodCallExpr)) {
            return null;
        }
        List<Condition> conditions = new ArrayList<>();
        boolean stream = false;
        Type element = null;
        for (int step = 0; step < MAX_STEPS && current instanceof MethodCallExpr call; step++) {
            String method = call.getNameAsString();
            if ((method.equals("filter") || method.equals("takeWhile")) && call.getArguments().size() == 1) {
                conditions.add(new Condition(Nodes.unwrap(call.getArgument(0)), true));
            } else if (method.equals("get") && call.getArguments().size() == 1) {
                if (!stream && !use.getNameAsString().equals("forEach")) {
                    return null;
                }
                MethodCallExpr collect = partition(call, conditions);
                if (collect == null) {
                    return null;
                }
                element = call.getScope().flatMap(LibraryTypes::declared)
                        .flatMap(map -> LibraryTypes.argument(map, 1))
                        .flatMap(group -> LibraryTypes.argument(group, 0)).orElse(null);
                call = collect;
                stream = false;
            } else if ((method.equals("stream") || method.equals("parallelStream")) && call.getArguments().isEmpty()) {
                stream = true;
            } else if (!PASS_THROUGH.contains(method)) {
                break;
            }
            if (call.getScope().isEmpty()) {
                return null;
            }
            current = Nodes.unwrap(call.getScope().get());
        }
        if (conditions.isEmpty() || !StreamInputs.factory(current, stream)
                && !LibraryTypes.matches(current, stream ? COLLECTIONS : STREAM)) {
            return null;
        }
        if (element == null) {
            element = LibraryTypes.declared(current).flatMap(source -> LibraryTypes.argument(source, 0)).orElse(null);
        }
        return new StreamSelection(element, List.copyOf(conditions), StreamInputs.excludesNull(current));
    }

    /** Вторая перегрузка partitioningBy может преобразовать элементы или заменить список агрегатом. */
    public static MethodCallExpr partition(MethodCallExpr get, List<Condition> conditions) {
        Boolean key = key(Nodes.unwrap(get.getArgument(0)));
        if (key == null || get.getScope().isEmpty()) {
            return null;
        }
        Expression map = Nodes.unwrap(get.getScope().get());
        if (map instanceof NameExpr name) {
            VariableDeclarator local = LocalTypes.stableLocal(name).orElse(null);
            if (local == null || !readOnly(local)) {
                return null;
            }
            map = local.getInitializer().map(Nodes::unwrap).orElse(null);
        }
        if (!(map instanceof MethodCallExpr collect) || !collect.getNameAsString().equals("collect")
                || collect.getArguments().size() != 1
                || !(Nodes.unwrap(collect.getArgument(0)) instanceof MethodCallExpr collector)
                || !collector.getNameAsString().equals("partitioningBy") || collector.getArguments().size() != 1
                || !LibrarySymbols.qualified(collector, "java.util.stream.Collectors")) {
            return null;
        }
        conditions.add(new Condition(Nodes.unwrap(collector.getArgument(0)), key));
        return collect;
    }

    public static Boolean key(Expression key) {
        if (key.isBooleanLiteralExpr()) {
            return key.asBooleanLiteralExpr().getValue();
        }
        if (LibrarySymbols.constantOwner(key, "java.lang.Boolean")) {
            return switch (LibrarySymbols.constantName(key)) {
                case "TRUE" -> Boolean.TRUE;
                case "FALSE" -> Boolean.FALSE;
                default -> null;
            };
        }
        return null;
    }

    public static boolean readOnly(VariableDeclarator local) {
        Node scope = Nodes.localBindingScope(local).orElse(null);
        return scope != null && scope.findFirst(NameExpr.class, name ->
                name.getNameAsString().equals(local.getNameAsString())
                        && LocalTypes.findDeclaration(name).orElse(null) == local && !readsGroup(name)).isEmpty();
    }

    public static boolean readsGroup(NameExpr name) {
        return name.getParentNode().orElse(null) instanceof MethodCallExpr get
                && get.getScope().orElse(null) == name && get.getNameAsString().equals("get")
                && get.getParentNode().orElse(null) instanceof MethodCallExpr use && use.getScope().orElse(null) == get
                && Set.of("stream", "parallelStream", "forEach").contains(use.getNameAsString());
    }
}
