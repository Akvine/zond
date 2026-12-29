package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import ru.akvine.zond.rules.support.BranchConditions.Path;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/** Восстанавливает событие, которое сохраняли в переменную или передавали локальному помощнику. */
public final class LogEventTrace {
    private static final int MAX_CALLS = 12;
    private static final int MAX_ACTIONS = 512;
    private final MethodCallExpr terminal;
    private final LogConditions conditions;
    private final LogEventPaths steps = new LogEventPaths();
    private boolean uncertain;
    private boolean enabled;
    private int callsLeft = MAX_CALLS;
    private int actionsLeft = MAX_ACTIONS;

    public LogEventTrace(MethodCallExpr terminal, MessageArguments context) {
        this.terminal = terminal;
        this.conditions = new LogConditions(context);
    }

    public Optional<LogEvent> read(Expression receiver) {
        if (!receiver.isNameExpr() && !receiver.isMethodCallExpr() && !receiver.isCastExpr()) {
            return Optional.empty();
        }
        CallFrame frame = new CallFrame(terminal);
        Expression start = origin(receiver, frame);
        Node boundary = boundary(terminal);
        if (!(start instanceof MethodCallExpr creation) || boundary == null
                || !Nodes.isInside(creation, boundary) || !start(creation, frame)) {
            return Optional.empty();
        }
        collect(boundary, creation, terminal, frame, creation, LogConditions.ALWAYS);
        List<Path> emitted = conditions.at(terminal, boundary, frame);
        return Optional.ofNullable(steps.build(enabled, uncertain || conditions.incomplete(), emitted));
    }

    public static Node boundary(Node use) {
        Node owner = Nodes.enclosingCallable(use).orElse(null);
        LambdaExpr lambda = use.findAncestor(LambdaExpr.class).orElse(null);
        return lambda != null && (owner == null || Nodes.isInside(lambda, owner)) ? lambda : owner;
    }

    /** Идентичность задаёт узел создания события, даже когда его текст совпадает с соседней записью. */
    public static Expression origin(Expression input, CallFrame frame) {
        Expression current = frame.definitions().source(input);
        for (int step = 0; step < LogEvent.LIMIT; step++) {
            if (current.isCastExpr()) {
                current = frame.definitions().source(current.asCastExpr().getExpression());
            } else if (current instanceof MethodCallExpr call && LogEvent.STEPS.contains(call.getNameAsString())
                    && call.getScope().isPresent()) {
                current = frame.definitions().source(call.getScope().get());
            } else {
                break;
            }
        }
        return current;
    }

    public boolean start(MethodCallExpr creation, CallFrame frame) {
        if (LogEvent.LEVELS.contains(creation.getNameAsString())) {
            enabled = LogEvent.enabled(creation, frame);
            return creation.getScope().filter(Loggers::isLogger).isPresent();
        }
        if (--callsLeft < 0) {
            return false;
        }
        MethodDeclaration method = CallFrame.target(creation);
        if (method == null || !LibraryTypes.isType(method.getType(), LogEvent.BUILDER)) {
            return false;
        }
        CallFrame nested = frame.enter(creation, method);
        List<ReturnStmt> returns = method.findAll(ReturnStmt.class, statement ->
                !Nodes.isInNestedScope(statement, method) && nested.facts().reachable(statement, method));
        if (returns.size() != 1 || returns.getFirst().getExpression().isEmpty()) {
            return false;
        }
        ReturnStmt result = returns.getFirst();
        Expression reference = origin(result.getExpression().get(), nested);
        if (!(reference instanceof MethodCallExpr first) || !start(first, nested)) {
            return false;
        }
        collect(method, first, result, nested, first, conditions.at(result, method, nested));
        return true;
    }

    public void collect(Node scope, MethodCallExpr begin, Node end, CallFrame frame, Node target,
                        List<Path> incoming) {
        List<MethodCallExpr> actions = new ArrayList<>();
        scope.walk(MethodCallExpr.class, call -> {
            if (call != begin && call != end && call.getEnd().isPresent()
                    && (begin == null || begin.getEnd().filter(call.getEnd().get()::isAfter).isPresent())
                    && end.getEnd().filter(call.getEnd().get()::isBefore).isPresent()
                    && !Nodes.isInNestedScope(call, scope)) {
                actions.add(call);
            }
        });
        actions.sort(Comparator.comparing(action -> action.getEnd().orElseThrow()));
        for (MethodCallExpr call : actions) {
            if (--actionsLeft < 0 || steps.full()) {
                uncertain = true;
                return;
            }
            if (LogEvent.STEPS.contains(call.getNameAsString()) && call.getScope().isPresent()
                    && matches(call.getScope().get(), frame, target)) {
                if (reachable(call, scope, end, frame)) {
                    steps.add(LogEvent.Step.of(call, frame), conditions.both(incoming, conditions.at(call, scope, frame)));
                }
            } else if (!call.getArguments().isEmpty()) {
                helper(call, scope, end, frame, target, incoming);
            }
        }
    }

    public static boolean matches(Expression input, CallFrame frame, Node target) {
        Expression first = origin(input, frame);
        return first == target || target instanceof Parameter && LocalTypes.findDeclaration(first).orElse(null) == target;
    }

    public void helper(MethodCallExpr call, Node scope, Node end, CallFrame frame, Node target,
                       List<Path> incoming) {
        for (int index = 0; index < call.getArguments().size(); index++) {
            Expression input = call.getArgument(index);
            if (!matches(input, frame, target) || !reachable(call, scope, end, frame)) {
                continue;
            }
            if (--callsLeft < 0) {
                uncertain = true;
                return;
            }
            MethodDeclaration method = CallFrame.target(call);
            if (method == null || !LibraryTypes.isType(method.getParameter(index).getType(), LogEvent.BUILDER)) {
                uncertain = true;
                return;
            }
            List<Path> guards = conditions.both(incoming, conditions.at(call, scope, frame));
            if (!guards.isEmpty()) {
                collect(method, null, method, frame.enter(call, method), method.getParameter(index), guards);
            }
            return;
        }
    }

    public boolean reachable(MethodCallExpr action, Node scope, Node end, CallFrame frame) {
        if (Branches.areExclusive(action, end) || !frame.facts().reachable(action, scope)) {
            return false;
        }
        for (Node child = action; child != scope && child.getParentNode().isPresent();) {
            Node parent = child.getParentNode().get();
            if (Nodes.isInside(end, child)) {
                break;
            }
            if (Nodes.isLoop(parent) || child instanceof SwitchEntry) {
                uncertain = true;
                return false;
            }
            child = parent;
        }
        return true;
    }
}
