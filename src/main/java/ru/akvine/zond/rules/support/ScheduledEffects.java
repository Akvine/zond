package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Отделяет работу каждой реплики от единственного действия над общими данными. */
public final class ScheduledEffects {
    public enum Scope {
        PER_INSTANCE, SHARED_OR_UNKNOWN, CHECK_EXTERNAL_EFFECT
    }

    private static final int MAX_METHODS = 32;
    private static final Set<String> LOCAL_MAPS = Set.of("HashMap", "LinkedHashMap", "ConcurrentHashMap",
            "TreeMap", "ConcurrentSkipListMap", "Properties");
    private static final Set<String> MAP_WRITES = Set.of("replace", "replaceAll", "put", "putAll", "putIfAbsent",
            "compute", "computeIfAbsent", "merge");
    private static final Set<String> REQUESTS = Set.of("postForEntity", "postForObject", "exchange", "post", "put");
    private static final Pattern ACCESSOR = Pattern.compile("(?:get|is)[A-Z].*");
    private static final Set<String> VIEWS = Set.of("unmodifiableCollection", "unmodifiableMap",
            "unmodifiableList", "unmodifiableSet", "unmodifiableSortedMap", "unmodifiableSortedSet");
    private static final Pattern COMMAND = Pattern.compile(
            "^(?:save|persist|flush|insert|write|update|delete|send|push|publish|remove|execute|pay|charge|submit|dispatch|emit)(?:[A-Z].*)?$");
    private static final Pattern RETENTION = Pattern.compile(
            "(?is)^\\s*delete\\s+from\\s+[^;]+\\bwhere\\b[^;]+\\b\\w+\\s*<\\s*[:?][\\w]*\\s*;?\\s*$");
    private final CallGraph graph;
    private boolean localWrite;
    private boolean expiration;
    private boolean logging;
    private boolean external;
    private boolean unknown;

    private ScheduledEffects(CallGraph graph) {
        this.graph = graph;
    }

    public static Scope scope(CallGraph graph, MethodDeclaration method) {
        return new ScheduledEffects(graph).inspect(method);
    }

    private Scope inspect(MethodDeclaration start) {
        Set<MethodDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<MethodDeclaration> pending = new ArrayDeque<>();
        pending.add(start);
        while (!pending.isEmpty()) {
            MethodDeclaration method = pending.removeFirst();
            if (!seen.add(method)) {
                continue;
            }
            if (seen.size() > MAX_METHODS) {
                return Scope.SHARED_OR_UNKNOWN;
            }
            if (method.findFirst(MethodReferenceExpr.class).isPresent()) {
                unknown = true;
            }
            for (AssignExpr assign : method.findAll(AssignExpr.class)) {
                if (field(assign.getTarget()) != null) {
                    localWrite = true;
                }
            }
            for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
                if (requiresCoordination(call, pending)) {
                    return Scope.SHARED_OR_UNKNOWN;
                }
            }
        }
        if (external || unknown) {
            return localWrite ? Scope.CHECK_EXTERNAL_EFFECT : Scope.SHARED_OR_UNKNOWN;
        }
        return localWrite || expiration || logging ? Scope.PER_INSTANCE : Scope.SHARED_OR_UNKNOWN;
    }

    private boolean requiresCoordination(MethodCallExpr call, ArrayDeque<MethodDeclaration> pending) {
        String name = call.getNameAsString();
        if (Loggers.isLogCall(call)) {
            logging = true;
            return false;
        }
        if (MAP_WRITES.contains(name) && call.getScope().filter(this::isOwnMap).isPresent()) {
            localWrite = true;
            return false;
        }
        MethodDeclaration contract = graph.declarationOf(call).orElse(null);
        if (contract != null && isRetentionDelete(contract)) {
            expiration = true;
            return false;
        }
        List<MethodDeclaration> targets = graph.targetsOf(call).stream()
                .filter(method -> method.getBody().isPresent()).toList();
        if (targets.isEmpty() && contract != null && Annotations.has(contract, "GetMapping")) {
            return false;
        }
        if (Repositories.isRepositoryCall(call)
                || COMMAND.matcher(name).matches() && !(name.startsWith("delete") && !targets.isEmpty())) {
            return true;
        }
        if (!targets.isEmpty()) {
            pending.addAll(targets);
        } else if (REQUESTS.contains(name)) {
            external = true;
        } else if (!readOrFormat(call)) {
            unknown = true;
        }
        return false;
    }

    private boolean isRetentionDelete(MethodDeclaration contract) {
        return Annotations.has(contract, "Modifying") && Annotations.find(contract, "Query")
                .flatMap(query -> query.findFirst(StringLiteralExpr.class))
                .filter(text -> RETENTION.matcher(text.asString()).matches()).isPresent();
    }

    private boolean readOrFormat(MethodCallExpr call) {
        String name = call.getNameAsString();
        return MethodEffects.valueOperation(call)
                || VIEWS.contains(name) && MethodCalls.isStaticCallOn(call, "java.util.Collections")
                || call.getArguments().isEmpty() && ACCESSOR.matcher(name).matches() && !name.startsWith("getAnd")
                || name.equals("get") && call.getScope().flatMap(LocalTypes::typeOf)
                .filter(type -> type.equals("Map") || LOCAL_MAPS.contains(type)).isPresent()
                || switch (name) {
                    case "now", "minusDays", "minusHours", "minusMinutes", "minusSeconds", "nonNull", "contains",
                            "containsKey", "entrySet", "values", "keySet", "size", "equals", "toString", "format",
                            "getMessage", "append", "valueOf", "runWithSystem", "requireNonNull", "of", "asList" -> true;
                    default -> false;
                };
    }

    private boolean isOwnMap(Expression receiver) {
        VariableDeclarator member = field(receiver);
        return member != null && member.getInitializer().filter(Expression::isObjectCreationExpr)
                .map(initial -> initial.asObjectCreationExpr().getType().getNameAsString())
                .filter(LOCAL_MAPS::contains).isPresent();
    }

    private VariableDeclarator field(Expression expression) {
        return LocalTypes.findDeclaration(expression).filter(VariableDeclarator.class::isInstance)
                .map(VariableDeclarator.class::cast)
                .filter(variable -> variable.getParentNode().orElse(null) instanceof FieldDeclaration owner
                        && !owner.isStatic()).orElse(null);
    }
}
