package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.YieldStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Ленивое разбиение только по условиям, влияющим на ответ. Одно и то же условие нельзя выбрать дважды по-разному. */
public final class ResponsePath {
    private static final int MAX_ALTERNATIVES = 24;
    private static final int MAX_DEPTH = 10;
    private static final int MAX_DECISIONS = 32;
    private final Map<Node, Integer> choices;
    private final Deque<Map<Node, Integer>> alternatives;
    private final Map<Node, Expression> arguments;
    private final List<MethodDeclaration> stack;
    private final Node exit;
    private final Map<Node, Boolean> observed = new IdentityHashMap<>();

    private ResponsePath(Map<Node, Integer> choices, Deque<Map<Node, Integer>> alternatives, Map<Node, Expression> arguments,
                         List<MethodDeclaration> stack, Node exit) {
        this.choices = choices;
        this.alternatives = alternatives;
        this.arguments = arguments;
        this.stack = stack;
        this.exit = exit;
    }

    public static List<WebReply> branches(WebHandler handler, Expression expression) {
        List<WebReply> result = new ArrayList<>();
        explore(handler.method(), expression, path -> {
            if (path.reachable(expression, handler.method())) {
                WebReply branch = WebReply.onPath(handler, expression, path);
                if (branch != null) {
                    result.add(branch);
                }
            }
        });
        return result;
    }

    public static void explore(Node owner, Node exit, Consumer<ResponsePath> inspect) {
        Deque<Map<Node, Integer>> pending = new ArrayDeque<>();
        pending.add(new IdentityHashMap<>());
        List<MethodDeclaration> stack = owner instanceof MethodDeclaration method ? List.of(method) : List.of();
        for (int step = 0; step < MAX_ALTERNATIVES && !pending.isEmpty(); step++) {
            ResponsePath path = new ResponsePath(pending.removeFirst(), pending, new IdentityHashMap<>(), stack, exit);
            inspect.accept(path);
        }
    }

    private int choice(Node key, int count) {
        Integer selected = choices.get(key);
        if (selected != null) {
            return Math.min(selected, count - 1);
        }
        if (count > 1 && choices.size() < MAX_DECISIONS) {
            for (int i = 1; i < count && alternatives.size() < MAX_ALTERNATIVES; i++) {
                Map<Node, Integer> other = new IdentityHashMap<>(choices);
                other.put(key, i);
                alternatives.addLast(other);
            }
            choices.put(key, 0);
        }
        return 0;
    }

    public Expression value(Expression source) {
        return resolve(source, false);
    }

    public Expression initial(Expression source) {
        return resolve(source, true);
    }

    private Expression resolve(Expression source, boolean followNames) {
        Expression current = Nodes.unwrap(source);
        for (int depth = 0; depth < MAX_DEPTH; depth++) {
            Expression next;
            if (current instanceof NameExpr name) {
                Node declared = LocalTypes.findDeclaration(name).orElse(null);
                next = declared == null ? null : arguments.get(declared);
                if (next == null && followNames && declared instanceof VariableDeclarator variable
                        && variable.getParentNode().filter(FieldDeclaration.class::isInstance).isEmpty()) {
                    next = !ConstantValues.isReassigned(variable) ? variable.getInitializer().orElse(null)
                            : definition(name);
                }
            } else if (current instanceof ConditionalExpr branch) {
                next = truth(branch.getCondition()) ? branch.getThenExpr() : branch.getElseExpr();
            } else if (current instanceof SwitchExpr selection) {
                next = branch(selection);
            } else {
                break;
            }
            if (next == null || next == current) {
                break;
            }
            current = Nodes.unwrap(next);
        }
        return current;
    }

    private Expression definition(NameExpr reference) {
        MethodDeclaration owner = reference.findAncestor(MethodDeclaration.class).orElse(null);
        if (owner == null) {
            return null;
        }
        Set<Node> origins = ReachingDefinitions.of(owner).definitionsOf(reference).orElse(Set.of());
        if (origins.size() > MAX_ALTERNATIVES) {
            return null;
        }
        // Ветвь уже выбрана. Более поздняя запись в той же ветви замещает начальное значение.
        Expression latest = null;
        for (Node origin : origins) {
            if (!reachable(origin, owner)) {
                continue;
            }
            Expression candidate;
            if (origin instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
                candidate = assignment.getValue();
            } else if (origin instanceof VariableDeclarator variable && variable.getInitializer().isPresent()) {
                candidate = variable.getInitializer().get();
            } else {
                return null;
            }
            if (origins.size() > 1 && !ordered(origin, owner)) {
                return null;
            }
            if (latest == null || candidate.getBegin().isPresent() && latest.getBegin().isPresent()
                    && candidate.getBegin().get().isAfter(latest.getBegin().get())) {
                latest = candidate;
            }
        }
        return latest;
    }

    private static boolean ordered(Node origin, Node owner) {
        for (Node next = origin; next != null && next != owner; next = next.getParentNode().orElse(null)) {
            if (Nodes.isLoop(next) || next instanceof SwitchEntry
                    || next instanceof CatchClause) {
                return false;
            }
        }
        return true;
    }

    private Expression branch(SwitchExpr selection) {
        if (selection.getEntries().isEmpty() || selection.getEntries().size() > MAX_ALTERNATIVES) {
            return null;
        }
        Object selected = ConstantValues.evaluate(Nodes.unwrap(selection.getSelector())).orElse(null);
        List<Expression> possible = new ArrayList<>();
        Expression fallback = null;
        for (SwitchEntry entry : selection.getEntries()) {
            if (entry.getStatements().size() != 1) {
                return null;
            }
            Statement statement = entry.getStatement(0);
            if (statement.isThrowStmt()) {
                continue;
            }
            Expression produced = result(statement);
            if (produced == null) {
                return null;
            }
            if (selected == null) {
                possible.add(produced);
            } else if (entry.getLabels().isEmpty()) {
                fallback = produced;
            } else if (entry.getLabels().stream().anyMatch(label -> ConstantValues.evaluate(label).filter(selected::equals).isPresent())) {
                return produced;
            }
        }
        return possible.isEmpty() ? fallback : possible.get(choice(selection, possible.size()));
    }

    private static Expression result(Statement statement) {
        if (statement instanceof ExpressionStmt item) {
            return item.getExpression();
        }
        if (statement instanceof BlockStmt block && !block.getStatements().isEmpty()
                && block.getStatement(block.getStatements().size() - 1) instanceof YieldStmt value) {
            return value.getExpression();
        }
        return statement instanceof YieldStmt yielded ? yielded.getExpression() : null;
    }

    public boolean reachable(Node node, Node owner) {
        for (Node child = node; child != null && child != owner; ) {
            Node parent = child.getParentNode().orElse(null);
            if (parent instanceof IfStmt branch && child != branch.getCondition()
                    && truth(branch.getCondition()) != (child == branch.getThenStmt())) {
                return false;
            }
            if (parent instanceof ConditionalExpr branch && child != branch.getCondition()
                    && truth(branch.getCondition()) != (child == branch.getThenExpr())) {
                return false;
            }
            if (parent instanceof BlockStmt block && child instanceof Statement && stoppedBefore(block, child)) {
                return false;
            }
            child = parent;
        }
        return true;
    }

    private boolean stoppedBefore(BlockStmt block, Node target) {
        for (Statement earlier : block.getStatements()) {
            if (earlier == target) {
                break;
            }
            if (earlier.isReturnStmt() || earlier.isThrowStmt()) {
                return true;
            }
            if (earlier instanceof IfStmt branch) {
                boolean thenExits = exits(branch.getThenStmt());
                boolean elseExits = branch.getElseStmt().filter(ResponsePath::exits).isPresent();
                if ((thenExits || elseExits) && (truth(branch.getCondition()) ? thenExits : elseExits)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean exits(Statement statement) {
        if (statement instanceof BlockStmt block) {
            return block.getStatements().getLast().filter(ResponsePath::exits).isPresent();
        }
        return statement.isReturnStmt() || statement.isThrowStmt();
    }

    /** Сохранённое значение проверки объекта, например response.isCommitted() после flushBuffer(). */
    public void observe(Expression expression, boolean value) {
        observed.put(expression, value);
    }

    private boolean truth(Expression condition) {
        return truth(condition, 0);
    }

    private boolean truth(Expression condition, int level) {
        Expression current = Nodes.unwrap(condition);
        boolean expected = true;
        for (int step = 0; step < MAX_DEPTH; step++) {
            if (current instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
                current = Nodes.unwrap(unary.getExpression());
                expected = !expected;
                continue;
            }
            if (current instanceof NameExpr name) {
                Node declared = LocalTypes.findDeclaration(name).orElse(null);
                if (declared != null && arguments.containsKey(declared)) {
                    current = Nodes.unwrap(arguments.get(declared));
                    continue;
                }
            }
            break;
        }
        Boolean fact = observed.get(current);
        if (fact != null) {
            return fact == expected;
        }
        if (level < MAX_DEPTH && current instanceof BinaryExpr pair) {
            Expression left = pair.getLeft();
            Expression right = pair.getRight();
            switch (pair.getOperator()) {
                case AND -> {
                    return (truth(left, level + 1) && truth(right, level + 1)) == expected;
                }
                case OR -> {
                    return (truth(left, level + 1) || truth(right, level + 1)) == expected;
                }
                case EQUALS, NOT_EQUALS -> {
                    if (right.isBooleanLiteralExpr() || left.isBooleanLiteralExpr()) {
                        boolean equal = truth(left, level + 1) == truth(right, level + 1);
                        return (equal == (pair.getOperator() == BinaryExpr.Operator.EQUALS)) == expected;
                    }
                }
                default -> {
                    // Прочие операции разбираются константным вычислителем.
                }
            }
        }
        Object fixed = ConstantValues.evaluate(current).orElse(null);
        if (fixed instanceof Boolean value) {
            return value == expected;
        }
        Node declared = current instanceof NameExpr ? LocalTypes.findDeclaration(current).orElse(null) : null;
        if (declared != null && !ConstantValues.isReassigned(declared)) {
            if (declared instanceof VariableDeclarator variable && variable.getInitializer().isPresent()) {
                Boolean initial = observed.get(Nodes.unwrap(variable.getInitializer().get()));
                if (initial != null) {
                    return initial == expected;
                }
            }
            if (Guards.guardedByBranch(exit, (test, positive) -> positive
                    && test instanceof NameExpr && LocalTypes.findDeclaration(test).orElse(null) == declared)) {
                return expected;
            }
            if (Guards.guardedByBranch(exit, (test, positive) -> !positive
                    && test instanceof NameExpr && LocalTypes.findDeclaration(test).orElse(null) == declared)) {
                return !expected;
            }
            return (choice(declared, 2) == 0) == expected;
        }
        return (choice(current, 2) == 0) == expected;
    }

    public record Returned(ResponsePath path, Expression expression) {
    }

    public ResponsePath enter(MethodCallExpr call, MethodDeclaration method) {
        if (stack.size() >= MAX_DEPTH || call.getArguments().size() > 10
                || method.getParameters().size() != call.getArguments().size()
                || stack.stream().anyMatch(active -> active == method)) {
            return null;
        }
        Map<Node, Expression> nested = new IdentityHashMap<>(arguments);
        for (int i = 0; i < method.getParameters().size(); i++) {
            Parameter parameter = method.getParameter(i);
            if (parameter.isVarArgs() || ConstantValues.isReassigned(parameter)) {
                return null;
            }
            nested.put(parameter, value(call.getArgument(i)));
        }
        List<MethodDeclaration> calls = new ArrayList<>(stack);
        calls.add(method);
        return new ResponsePath(choices, alternatives, nested, calls, exit);
    }

    public Returned delegate(MethodCallExpr call) {
        if (stack.size() >= MAX_DEPTH || call.getArguments().size() > 10) {
            return null;
        }
        TypeDeclaration<?> owner = call.findAncestor(TypeDeclaration.class).orElse(null);
        if (owner == null || call.getScope().filter(scope -> !scope.isThisExpr()
                && !(scope instanceof NameExpr name && name.getNameAsString().equals(owner.getNameAsString())
                && LocalTypes.findDeclaration(name).isEmpty())).isPresent()) {
            return null;
        }
        MethodDeclaration method = MethodCalls.findCallee(call, owner).orElse(null);
        if (method == null || method.getParameters().size() != call.getArguments().size()
                || !(method.isPrivate() || method.isStatic() || method.isFinal() || owner instanceof com.github.javaparser.ast.body.ClassOrInterfaceDeclaration type && type.isFinal())
                || method.getBody().isEmpty() || stack.stream().anyMatch(active -> active == method)) {
            return null;
        }
        ResponsePath child = enter(call, method);
        if (child == null) {
            return null;
        }
        List<ReturnStmt> returns = method.findAll(ReturnStmt.class).stream()
                .filter(item -> item.getExpression().isPresent() && !Nodes.isInNestedScope(item, method)
                        && child.reachable(item, method)).limit(MAX_ALTERNATIVES).toList();
        if (returns.isEmpty()) {
            return null;
        }
        ReturnStmt selected = returns.get(choice(call, returns.size()));
        return new Returned(child, child.value(selected.getExpression().orElseThrow()));
    }
}
