package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Наблюдаемые операции ввода-вывода. Отсутствие ввода-вывода не означает отсутствия записи в поле.
 * Неизвестный получатель, неполное тело и рекурсия не доказывают локальность.
 */
public final class MethodEffects {
    public enum Effect {
        DATABASE, NETWORK, FILE, UNKNOWN
    }

    private static final int MAX_EDGES = 4096;

    public record Visit(MethodDeclaration method, boolean leaving) {
    }

    private static final Set<String> VALUE_TYPES = Set.of(
            "String", "Character", "Boolean", "Byte", "Short", "Integer", "Long", "Float", "Double",
            "Math", "StrictMath", "BigInteger", "BigDecimal", "LocalDate", "LocalTime", "LocalDateTime",
            "Instant", "UUID", "Duration");
    private static final Set<String> CONVERSIONS = Set.of(
            "toString", "valueOf", "parseInt", "parseLong", "parseDouble", "intValue", "longValue",
            "doubleValue", "toUpperCase", "toLowerCase", "substring", "strip", "trim", "replace",
            "isEmpty", "isBlank", "length", "charAt", "startsWith", "endsWith", "concat",
            "min", "max", "abs", "round", "signum", "compare", "toHexString", "toBinaryString",
            "add", "subtract", "multiply", "divide", "setScale", "toPlainString", "getYear", "getMonthValue");
    private static final Set<String> QUERIES = Set.of(
            "Query", "NativeQuery", "Modifying", "Procedure", "Select", "Insert", "Update", "Delete");

    private final CallGraph graph;
    private final OperationIndex operations;
    private final Map<MethodDeclaration, Set<Effect>> summaries =
            Collections.synchronizedMap(new IdentityHashMap<>());

    public MethodEffects(CallGraph graph, OperationIndex operations) {
        this.graph = graph;
        this.operations = operations;
    }

    public boolean mayAccessDatabase(Collection<MethodDeclaration> targets) {
        if (targets.isEmpty()) {
            return true;
        }
        for (MethodDeclaration target : targets) {
            Set<Effect> effects = of(target);
            if (effects.contains(Effect.DATABASE) || effects.contains(Effect.UNKNOWN)) {
                return true;
            }
        }
        return false;
    }

    public Set<Effect> of(MethodDeclaration method) {
        Set<Effect> cached = summaries.get(method);
        if (cached != null) {
            return cached;
        }
        // Кэшируем только полный результат обхода от корня. Промежуточный результат
        // в цикле зависит от того, какие вызывающие методы уже лежат в стеке.
        Set<Effect> result = collect(method);
        Set<Effect> concurrent = summaries.putIfAbsent(method, result);
        return concurrent == null ? result : concurrent;
    }

    private Set<Effect> collect(MethodDeclaration root) {
        EnumSet<Effect> result = EnumSet.noneOf(Effect.class);
        Set<MethodDeclaration> active = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<MethodDeclaration> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Visit> pending = new ArrayDeque<>();
        pending.push(new Visit(root, false));
        int work = 0;
        while (!pending.isEmpty()) {
            Visit visit = pending.pop();
            MethodDeclaration method = visit.method();
            if (visit.leaving()) {
                active.remove(method);
                continue;
            }
            if (++work > MAX_EDGES) {
                result.add(Effect.UNKNOWN);
                break;
            }
            if (!visited.add(method)) {
                if (active.contains(method)) {
                    result.add(Effect.UNKNOWN);
                }
                continue;
            }
            if (Annotations.hasAny(method, QUERIES)) {
                result.add(Effect.DATABASE);
                continue;
            }
            if (method.getBody().isEmpty() || method.getBody().get().getStatements().isEmpty()) {
                result.add(Effect.UNKNOWN);
                continue;
            }
            active.add(method);
            pending.push(new Visit(method, true));
            for (Node node : operations.sitesOf(method)) {
                classify(node, pending, result);
            }
            if (!method.isStatic() && !method.isPrivate() && !method.isFinal()) {
                for (MethodDeclaration override : graph.overrides(method)) {
                    pending.push(new Visit(override, false));
                }
            }
            if (pending.size() > MAX_EDGES) {
                result.add(Effect.UNKNOWN);
                break;
            }
        }
        return Set.copyOf(result);
    }

    private void classify(Node site, Deque<Visit> pending, Set<Effect> result) {
        if (operations.simulated(site) || ReturnedCallbacks.deferred(site, null)) {
            return;
        }
        if (site instanceof MethodCallExpr call && operations.executesSql(call)) {
            result.add(Effect.DATABASE);
        } else if (operations.network(site).isPresent()) {
            result.add(Effect.NETWORK);
        } else if (operations.file(site).isPresent()) {
            result.add(Effect.FILE);
        } else if (site instanceof MethodCallExpr call) {
            List<MethodDeclaration> targets = graph.targetsOf(call);
            if (targets.isEmpty() && !valueOperation(call) && !LocalRepositoryOperations.local(call)) {
                Optional<List<MethodDeclaration>> callbacks = ProviderInitialization.callbacks(call);
                if (callbacks.isEmpty()) {
                    result.add(Effect.UNKNOWN);
                } else {
                    targets = callbacks.get();
                }
            }
            for (MethodDeclaration target : targets) {
                pending.push(new Visit(target, false));
            }
        } else if (site instanceof ObjectCreationExpr creation
                && !VALUE_TYPES.contains(creation.getType().getNameAsString())
                && !(creation.getAnonymousClassBody().isEmpty()
                && LibraryTypes.isType(creation.getType(), "java.lang.IllegalArgumentException"))) {
            result.add(Effect.UNKNOWN);
        }
    }

    public static boolean valueOperation(MethodCallExpr call) {
        if (call.getScope().isEmpty() || !CONVERSIONS.contains(call.getNameAsString())) {
            return false;
        }
        Expression scope = call.getScope().get();
        if (scope.isStringLiteralExpr()) {
            return true;
        }
        if (scope.isNameExpr() && VALUE_TYPES.contains(scope.asNameExpr().getNameAsString())) {
            return !Types.isDeclaredInProject(call) && LocalTypes.findDeclaration(scope).isEmpty();
        }
        return LocalTypes.typeOf(scope).filter(VALUE_TYPES::contains).isPresent() && !Types.isDeclaredInProject(call);
    }
}
