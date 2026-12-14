package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Доказательства локальности объекта и непрерывности критического участка без явного графа задач. */
public final class SharedState {
    private SharedState() {}

    public static Node origin(Expression expression) {
        Expression current = Nodes.unwrap(expression);
        for (int i = 0; i < 16; i++) {
            Node declaration = LocalTypes.findDeclaration(current).orElse(null);
            if (!(declaration instanceof VariableDeclarator variable) || variable.getInitializer().isEmpty()
                    || variable.getParentNode().orElse(null) instanceof FieldDeclaration || ConstantValues.isReassigned(variable)) {
                return declaration;
            }
            Expression initial = Nodes.unwrap(variable.getInitializer().get());
            if (!initial.isNameExpr() && !initial.isFieldAccessExpr()) {
                return declaration;
            }
            current = initial;
        }
        return null;
    }

    public static boolean sameObject(Expression first, Expression second) {
        Node source = origin(first);
        return source == null ? Evidence.same(first, second) : source == origin(second);
    }

    /** Каждый псевдоним свежего объекта используется только как получатель вызова в том же теле. */
    public static boolean confined(Expression expression) {
        if (!(origin(expression) instanceof VariableDeclarator variable)
                || variable.getParentNode().orElse(null) instanceof FieldDeclaration
                || !TaskMemory.stableReference(variable)
                || variable.getInitializer().map(Nodes::unwrap).filter(Expression::isObjectCreationExpr).isEmpty()) {
            return false;
        }
        Node scope = execution(variable);
        if (scope == null) {
            return false;
        }
        Set<Node> aliases = Collections.newSetFromMap(new IdentityHashMap<>());
        aliases.add(variable);
        for (NameExpr use : scope.findAll(NameExpr.class)) {
            if (!aliases.contains(LocalTypes.findDeclaration(use).orElse(null))) {
                continue;
            }
            if (execution(use) != scope) {
                return false;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator alias && TaskMemory.stableReference(alias)) {
                aliases.add(alias);
            } else if (!(parent instanceof MethodCallExpr call && call.getScope().orElse(null) == use)
                    && !(parent instanceof SynchronizedStmt monitor && monitor.getExpression() == use)) {
                return false;
            }
        }
        return true;
    }

    public static Node execution(Node node) {
        for (Node owner = node.getParentNode().orElse(null); owner != null; owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof LambdaExpr || owner instanceof BodyDeclaration<?>) {
                return owner;
            }
        }
        return null;
    }

    /** Два synchronized на одном объекте не образуют непрерывный критический участок. */
    public static boolean protectedTogether(MethodCallExpr read, MethodCallExpr write) {
        Node boundary = execution(write);
        if (boundary == null || execution(read) != boundary) {
            return false;
        }
        for (Node node = write.getParentNode().orElse(null); node != null && node != boundary;
                node = node.getParentNode().orElse(null)) {
            if (node instanceof SynchronizedStmt monitor && Nodes.isInside(read, monitor.getBody())
                    && Nodes.isInside(write, monitor.getBody()) && !monitor.getExpression().isObjectCreationExpr()
                    && !confined(monitor.getExpression())) {
                return true;
            }
            if (node instanceof TryStmt attempt && Nodes.isInside(read, attempt.getTryBlock())
                    && Nodes.isInside(write, attempt.getTryBlock()) && explicitLock(attempt)) {
                return true;
            }
        }
        return boundary instanceof MethodDeclaration method && method.isSynchronized();
    }

    public static boolean explicitLock(TryStmt attempt) {
        if (!(attempt.getParentNode().orElse(null) instanceof BlockStmt block) || attempt.getFinallyBlock().isEmpty()) {
            return false;
        }
        for (int i = 1; i < block.getStatements().size(); i++) {
            if (block.getStatement(i) != attempt) {
                continue;
            }
            Statement before = block.getStatement(i - 1);
            if (!before.isExpressionStmt() || !(before.asExpressionStmt().getExpression() instanceof MethodCallExpr acquire)
                    || !Evidence.named(acquire, "lock", "lockInterruptibly") || acquire.getScope().isEmpty()
                    || confined(acquire.getScope().get())) {
                return false;
            }
            Expression lock = acquire.getScope().get();
            if (attempt.getTryBlock().findFirst(MethodCallExpr.class, call -> call.getNameAsString().equals("unlock")
                    && call.getScope().filter(scope -> sameObject(scope, lock)).isPresent()).isPresent()) {
                return false;
            }
            return attempt.getFinallyBlock().get().getStatements().stream().anyMatch(statement ->
                    statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof MethodCallExpr release
                            && release.getNameAsString().equals("unlock")
                            && release.getScope().filter(scope -> sameObject(scope, lock)).isPresent());
        }
        return false;
    }
}
