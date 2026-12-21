package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Исключение до завершения tryLock оставляет флаг false, даже если переменная блокировки ещё null. */
public final class GuardedLockArguments {
    private static final Set<String> LOCK_TYPES = Set.of(
            "Lock", "ReadLock", "WriteLock", "ReentrantLock", "RLock", "RReadLock", "RWriteLock");

    private GuardedLockArguments() {
    }

    public static boolean safe(MethodCallExpr call, int index, MethodDeclaration target) {
        if (target == null || target.getBody().isEmpty() || target.getParameters().size() != call.getArguments().size()
                || !(call.getArgument(index) instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator lock)
                || !LOCK_TYPES.contains(LocalTypes.typeName(lock.getType()))) {
            return false;
        }
        TryStmt block = call.findAncestor(TryStmt.class).orElse(null);
        if (block == null || !(block.getParentNode().orElse(null) instanceof BlockStmt parent)
                || block.getFinallyBlock().filter(body -> body.isAncestorOf(call)).isEmpty()
                        && block.getCatchClauses().stream().map(CatchClause::getBody)
                                .noneMatch(body -> body.isAncestorOf(call))
                || !declaredIn(lock, parent)) {
            return false;
        }
        for (int i = 0; i < call.getArguments().size(); i++) {
            if (i != index && target.getParameter(i).getType().asString().equals("boolean")
                    && call.getArgument(i) instanceof NameExpr argument
                    && LocalTypes.findDeclaration(argument).orElse(null) instanceof VariableDeclarator flag
                    && declaredIn(flag, parent)
                    && onlySetByLock(parent, block, flag, lock)
                    && readsOnlyWhenHeld(target, target.getParameter(index), target.getParameter(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean declaredIn(VariableDeclarator variable, BlockStmt block) {
        return variable.getParentNode().filter(VariableDeclarationExpr.class::isInstance)
                .flatMap(Node::getParentNode).flatMap(Node::getParentNode).orElse(null) == block;
    }

    private static boolean onlySetByLock(BlockStmt parent, TryStmt block, VariableDeclarator flag,
                                         VariableDeclarator lock) {
        if (flag.getInitializer().filter(Expression::isBooleanLiteralExpr)
                .filter(initial -> !initial.asBooleanLiteralExpr().getValue()).isEmpty()) {
            return false;
        }
        AssignExpr acquired = null;
        AssignExpr initialized = null;
        for (AssignExpr write : parent.findAll(AssignExpr.class)) {
            Node variable = LocalTypes.findDeclaration(write.getTarget()).orElse(null);
            if (variable == flag) {
                if (acquired != null || write.getOperator() != AssignExpr.Operator.ASSIGN
                        || !(write.getValue() instanceof MethodCallExpr attempt)
                        || !attempt.getNameAsString().equals("tryLock")
                        || attempt.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) != lock
                        || attempt.getArguments().stream().anyMatch(value -> value.findFirst(AssignExpr.class).isPresent())) {
                    return false;
                }
                acquired = write;
            } else if (variable == lock) {
                if (initialized != null) {
                    return false;
                }
                initialized = write;
            }
        }
        if (acquired == null || !direct(acquired, block.getTryBlock())) {
            return false;
        }
        return initialized == null || direct(initialized, block.getTryBlock())
                && initialized.getEnd().orElseThrow().isBefore(acquired.getBegin().orElseThrow());
    }

    private static boolean direct(AssignExpr assignment, BlockStmt body) {
        return assignment.getParentNode().filter(ExpressionStmt.class::isInstance)
                .flatMap(Node::getParentNode).orElse(null) == body;
    }

    private static boolean readsOnlyWhenHeld(MethodDeclaration method, Parameter lock, Parameter flag) {
        BlockStmt body = method.getBody().orElseThrow();
        if (body.findFirst(AssignExpr.class,
                write -> LocalTypes.findDeclaration(write.getTarget()).orElse(null) == flag).isPresent()) {
            return false;
        }
        List<NameExpr> uses = body.findAll(NameExpr.class,
                name -> LocalTypes.findDeclaration(name).orElse(null) == lock);
        return !uses.isEmpty() && uses.stream().allMatch(name -> !Nodes.isInNestedScope(name, method)
                && insideGuard(name, flag, method));
    }

    private static boolean insideGuard(NameExpr usage, Parameter flag, MethodDeclaration method) {
        Node child = usage;
        while (child != method) {
            Node parent = child.getParentNode().orElseThrow();
            if (parent instanceof IfStmt check && check.getThenStmt() == child
                    && Nodes.unwrap(check.getCondition()) instanceof NameExpr condition
                    && LocalTypes.findDeclaration(condition).orElse(null) == flag) {
                return true;
            }
            child = parent;
        }
        return false;
    }
}
