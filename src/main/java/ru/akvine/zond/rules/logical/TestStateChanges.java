package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Индекс изменений статических полей теста. Метод обходится один раз для всех его полей и вызовов. */
public final class TestStateChanges {
    private static final Set<String> RESET_ANNOTATIONS = Set.of("BeforeEach", "AfterEach", "Before", "After");
    private static final Set<String> MUTATORS = Set.of(
            "add", "addAll", "put", "putAll", "putIfAbsent", "remove", "removeAll", "removeIf", "retainAll",
            "clear", "set", "append", "incrementAndGet", "getAndIncrement", "decrementAndGet", "getAndDecrement",
            "getAndSet", "compareAndSet", "addAndGet", "getAndAdd", "updateAndGet", "getAndUpdate",
            "accumulateAndGet", "getAndAccumulate", "push", "pop", "offer", "poll", "pollFirst", "pollLast",
            "addFirst", "addLast", "removeFirst", "removeLast", "computeIfAbsent", "computeIfPresent", "compute",
            "replace", "replaceAll", "merge", "sort", "setLength", "deleteCharAt", "setCharAt");

    public record Invocation(MethodDeclaration method, boolean unconditional) {
    }

    public record Summary(Map<String, Node> changes, Set<String> resets, List<Invocation> calls) {
        public Summary() {
            this(new HashMap<>(), new HashSet<>(), new ArrayList<>());
        }
    }

    private final ClassOrInterfaceDeclaration owner;
    private final Map<String, VariableDeclarator> fields;
    private final Map<MethodDeclaration, Summary> summaries = new IdentityHashMap<>();

    public TestStateChanges(ClassOrInterfaceDeclaration owner, Map<String, VariableDeclarator> fields) {
        this.owner = owner;
        this.fields = fields;
    }

    public Map<String, Node> unisolated() {
        ArrayDeque<MethodDeclaration> tests = new ArrayDeque<>();
        ArrayDeque<MethodDeclaration> fixtures = new ArrayDeque<>();
        for (MethodDeclaration method : owner.getMethods()) {
            if (TestClasses.isTestMethod(method)) {
                tests.add(method);
            }
            if (method.getAnnotations().stream().anyMatch(a -> RESET_ANNOTATIONS.contains(a.getName().getIdentifier()))) {
                fixtures.add(method);
            }
        }
        Map<String, Node> changes = new HashMap<>();
        for (MethodDeclaration method : reachable(tests, false)) {
            summaries.get(method).changes().forEach(changes::putIfAbsent);
        }
        if (!changes.isEmpty()) {
            for (MethodDeclaration method : reachable(fixtures, true)) {
                summaries.get(method).resets().forEach(changes::remove);
            }
        }
        return changes;
    }

    public List<MethodDeclaration> reachable(ArrayDeque<MethodDeclaration> pending, boolean requireUnconditional) {
        Set<MethodDeclaration> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        List<MethodDeclaration> ordered = new ArrayList<>();
        while (!pending.isEmpty()) {
            MethodDeclaration method = pending.removeFirst();
            if (visited.add(method)) {
                ordered.add(method);
                Summary summary = summaries.computeIfAbsent(method, this::summarize);
                for (Invocation call : summary.calls()) {
                    if (!requireUnconditional || call.unconditional()) {
                        pending.add(call.method());
                    }
                }
            }
        }
        return ordered;
    }

    public Summary summarize(MethodDeclaration method) {
        Summary summary = new Summary();
        BlockStmt body = method.getBody().orElse(null);
        if (body == null) {
            return summary;
        }
        boolean unconditional = true;
        ArrayDeque<Node> pending = new ArrayDeque<>();
        for (Node statement : body.getStatements()) {
            pending.push(statement);
            while (!pending.isEmpty()) {
                Node node = pending.pop();
                if (node instanceof TypeDeclaration<?> || node instanceof MethodDeclaration
                        || node instanceof LambdaExpr && node.getParentNode().orElse(null) instanceof VariableDeclarator) {
                    continue;
                }
                boolean direct = unconditional && statement instanceof ExpressionStmt expression
                        && expression.getExpression() == node;
                if (node instanceof ReturnStmt) {
                    unconditional = false;
                } else if (node instanceof AssignExpr assignment) {
                    String name = target(assignment.getTarget());
                    if (name != null) {
                        boolean reset = direct && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                                && !Nodes.unwrap(assignment.getTarget()).isArrayAccessExpr()
                                && !reads(assignment.getValue(), name);
                        recordChange(summary, name, assignment, reset);
                    }
                } else if (node instanceof UnaryExpr unary && mutates(unary)) {
                    String name = target(unary.getExpression());
                    if (name != null) {
                        recordChange(summary, name, unary, false);
                    }
                } else if (node instanceof MethodCallExpr call) {
                    call(summary, call, direct);
                }
                List<Node> children = node.getChildNodes();
                for (int index = children.size() - 1; index >= 0; index--) {
                    pending.push(children.get(index));
                }
            }
        }
        return summary;
    }

    public boolean mutates(UnaryExpr expression) {
        return switch (expression.getOperator()) {
            case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
            default -> false;
        };
    }

    public void recordChange(Summary summary, String name, Node change, boolean reset) {
        summary.changes().putIfAbsent(name, change);
        if (reset) {
            summary.resets().add(name);
        }
    }

    public boolean reads(Expression value, String name) {
        return value.findFirst(Expression.class, part -> (part instanceof NameExpr || part instanceof FieldAccessExpr)
                && name.equals(target(part))).isPresent();
    }

    public void call(Summary summary, MethodCallExpr call, boolean direct) {
        String operation = call.getNameAsString();
        Expression receiver = call.getScope().orElse(null);
        if (receiver != null && MUTATORS.contains(operation)) {
            String name = target(receiver);
            if (name != null) {
                recordChange(summary, name, call, direct && clears(call, name));
                return;
            }
        }
        if (receiver != null && !ownReceiver(receiver)) {
            return;
        }
        List<MethodDeclaration> overloads = DeclaredMembers.of(owner).methods(operation);
        if (!overloads.isEmpty()) {
            MethodCalls.findCallee(call, overloads)
                    .ifPresent(callee -> summary.calls().add(new Invocation(callee, direct)));
        }
    }

    public boolean clears(MethodCallExpr call, String name) {
        if (call.getNameAsString().equals("clear")) {
            return call.getArguments().isEmpty();
        }
        if (call.getArguments().size() != 1) {
            return false;
        }
        Expression argument = Nodes.unwrap(call.getArgument(0));
        return switch (call.getNameAsString()) {
            case "set", "getAndSet" -> !reads(argument, name);
            case "setLength" -> argument.isIntegerLiteralExpr() && "0".equals(argument.asIntegerLiteralExpr().getValue());
            default -> false;
        };
    }

    public String target(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        while (value instanceof ArrayAccessExpr element) {
            value = Nodes.unwrap(element.getName());
        }
        if (value instanceof NameExpr name) {
            String id = name.getNameAsString();
            VariableDeclarator field = fields.get(id);
            if (field != null && LocalTypes.findDeclaration(name).orElse(null) == field) {
                return id;
            }
        }
        if (value instanceof FieldAccessExpr access && fields.containsKey(access.getNameAsString())
                && ownReceiver(access.getScope())) {
            return access.getNameAsString();
        }
        return null;
    }

    public boolean ownReceiver(Expression expression) {
        Expression receiver = Nodes.unwrap(expression);
        return receiver.isThisExpr() && receiver.asThisExpr().getTypeName().isEmpty()
                || receiver instanceof NameExpr name && owner.getNameAsString().equals(name.getNameAsString())
                && LocalTypes.findDeclaration(name).isEmpty();
    }
}
