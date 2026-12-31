package ru.akvine.zond.rules.performance;

import com.github.javaparser.Position;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.JdbcBatches;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Repositories;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Изменения между двумя выполнениями запроса. Для метода журнал строится при первой совпавшей паре. */
public final class ReadChanges {
    private static final Set<String> INVALIDATE = Set.of("clear", "detach", "evict", "close");
    private static final Set<String> ORM = Set.of("EntityManager", "Session");
    private static final Set<UnaryExpr.Operator> STEPS = Set.of(
            UnaryExpr.Operator.PREFIX_INCREMENT, UnaryExpr.Operator.PREFIX_DECREMENT,
            UnaryExpr.Operator.POSTFIX_INCREMENT, UnaryExpr.Operator.POSTFIX_DECREMENT);
    private static final Pattern MODIFY = Pattern.compile(
            "(?:set|add|put|clear|remove|delete|replace|compute|modify|increment|decrement|reset|sort|offer|poll"
                    + "|push|pop|append|insert|merge|swap|update|getAnd|next)(?:[A-Z].*)?");
    private static final Pattern WRITE = Pattern.compile(
            "(?:save|delete|remove|update|insert|persist|merge|flush|refresh|create|add|put|increment|decrement|lock"
                    + "|execute|process|handle|apply|change|modify|mark|register|assign|move|cancel|close|complete"
                    + "|approve|reject|pay|send|publish|sync|import|generate|reserve|release|clear|evict|reset|run"
                    + "|perform|start|stop|commit|rollback|transfer|activate|deactivate|block|unblock|confirm"
                    + "|decline|archive|restore|recalculate|rebuild|init|batchUpdate)(?:[A-Z].*)?");

    private final CallGraph graph;
    private final Map<MethodDeclaration, Map<Integer, Boolean>> writes = new IdentityHashMap<>();
    private final List<Change> events = new ArrayList<>();
    private Node indexed;

    public record Change(Position position, Node site, String root, boolean eviction) {
    }

    public ReadChanges(CallGraph graph) {
        this.graph = graph;
    }

    public ReadConditions unchanged(Node method, MethodCallExpr first, MethodCallExpr second, ReadUse.Key query,
                           boolean inTransaction, ReadConditions path) {
        if (indexed != method) {
            index(method);
        }
        Position start = first.getEnd().orElseThrow();
        Position end = second.getEnd().orElseThrow();
        LambdaExpr lambda = first.findAncestor(LambdaExpr.class).orElse(null);
        boolean evicted = false;
        for (int i = firstChange(start); i < events.size(); i++) {
            Change change = events.get(i);
            if (change.position().isAfter(end)) {
                break;
            }
            if (change.site() == first || change.site() == second
                    || change.root() != null && !query.dependsOn(change.root())
                    || change.site().findAncestor(LambdaExpr.class).orElse(null) != lambda) {
                continue;
            }
            if (change.eviction()) {
                evicted = true;
            } else if (change.site() instanceof MethodCallExpr call) {
                ReadConditions onWrite = ReadConditions.at(call, ReadUse.naming(null));
                if (path.compatible(onWrite)) {
                    path = path.and(onWrite.withoutWrite());
                }
            } else {
                return ReadConditions.NEVER;
            }
            if (!path.possible()) {
                return path;
            }
        }
        return inTransaction && !evicted ? ReadConditions.NEVER : path;
    }

    public int firstChange(Position position) {
        int start = 0;
        int end = events.size();
        while (start < end) {
            int middle = (start + end) >>> 1;
            if (events.get(middle).position().isBefore(position)) {
                start = middle + 1;
            } else {
                end = middle;
            }
        }
        return start;
    }

    public void index(Node method) {
        indexed = method;
        events.clear();
        method.walk(node -> {
            if (node instanceof AssignExpr assignment && Nodes.invocationOwner(node).orElse(null) == method) {
                change(assignment, assignment.getTarget());
            } else if (node instanceof UnaryExpr unary && STEPS.contains(unary.getOperator())
                    && Nodes.invocationOwner(node).orElse(null) == method) {
                change(unary, unary.getExpression());
            } else if (node instanceof MethodCallExpr call && Nodes.invocationOwner(node).orElse(null) == method) {
                if (invalidates(call)) {
                    events.add(new Change(call.getEnd().orElseThrow(), call, null, true));
                } else if (writes(call, ReadSummaries.CALL_DEPTH)) {
                    events.add(new Change(call.getEnd().orElseThrow(), call, null, false));
                } else {
                    if (MODIFY.matcher(call.getNameAsString()).matches()) {
                        call.getScope().ifPresent(receiver -> change(call, receiver));
                    }
                    for (MethodDeclaration target : graph.targetsOf(call)) {
                        if (target.getBody().isEmpty()) {
                            continue;
                        }
                        for (int index = 0; index < call.getArguments().size(); index++) {
                            if (new ArgumentWrites().modifies(target, index, 3)) {
                                change(call, call.getArgument(index));
                            }
                        }
                    }
                }
            }
        });
        events.sort(Comparator.comparing(Change::position));
    }

    public void change(Node site, Expression target) {
        Expression value = Nodes.unwrap(target);
        if (value.isArrayAccessExpr()) {
            value = Nodes.unwrap(value.asArrayAccessExpr().getName());
        }
        ReadValue.of(value, null).ifPresent(changed ->
                events.add(new Change(site.getEnd().orElseThrow(), site, changed.root(), false)));
    }

    public boolean writes(MethodCallExpr call, int depth) {
        String name = call.getNameAsString();
        Expression receiver = call.getScope().orElse(null);
        boolean mutating = WRITE.matcher(name).matches();
        if (receiver != null && mutating) {
            if (ReadArguments.fillsParameters(call) || LinearSources.isCollection(receiver) || LinearSources.isMap(receiver)) {
                return false;
            }
            if (JdbcBatches.isJdbcTemplate(receiver) || Repositories.isRepositoryCall(call)
                    || LocalTypes.typeOf(receiver).filter(ORM::contains).isPresent()) {
                return true;
            }
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        boolean resolved = false;
        for (MethodDeclaration target : targets) {
            if (target.getBody().isPresent() && depth > 0) {
                resolved = true;
                if (writesIn(target, depth - 1)) {
                    return true;
                }
            }
        }
        return !resolved && mutating;
    }

    public boolean writesIn(MethodDeclaration method, int depth) {
        Map<Integer, Boolean> levels = writes.computeIfAbsent(method, ignored -> new HashMap<>());
        Boolean known = levels.get(depth);
        if (known == null) {
            known = method.findFirst(MethodCallExpr.class, call -> !Nodes.isInNestedScope(call, method)
                    && !invalidates(call) && writes(call, depth)).isPresent();
            levels.put(depth, known);
        }
        return known;
    }

    public static boolean invalidates(MethodCallExpr call) {
        return INVALIDATE.contains(call.getNameAsString())
                && call.getScope().flatMap(LocalTypes::typeOf).filter(ORM::contains).isPresent();
    }

    public static boolean invalidatesContext(MethodDeclaration method) {
        return method.findFirst(MethodCallExpr.class, ReadChanges::invalidates).isPresent();
    }
}
