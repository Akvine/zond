package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;
import java.util.function.Predicate;

/** Ограничение ожидания относится к конкретному future и теряется при его замене. */
public final class FutureDeadlines {
    private static final Set<String> READY = Set.of("completedFuture", "failedFuture", "completedStage", "failedStage");

    private FutureDeadlines() {
    }

    public static boolean bounded(Expression receiver, MethodCallExpr wait, Predicate<Expression> completed) {
        if (limited(receiver, completed)) {
            return true;
        }
        if (!receiver.isNameExpr()) {
            return false;
        }
        Node declaration = LocalTypes.findDeclaration(receiver).orElse(null);
        if (declaration == null) {
            return false;
        }
        boolean bounded = declaration instanceof VariableDeclarator variable
                && variable.getInitializer().filter(value -> limited(value, completed)).isPresent();
        // Следующая итерация может ожидать другую задачу, даже когда присваивание ниже get().
        Node reset = reassigningLoop(wait, declaration);
        if (reset != null) {
            bounded = false;
        }
        Deque<Statement> preceding = new ArrayDeque<>();
        Node boundary = Nodes.enclosingCallable(wait).orElse(null);
        for (Node node = wait; node != null && node != boundary; node = node.getParentNode().orElse(null)) {
            if (node.getParentNode().orElse(null) instanceof BlockStmt block) {
                int index = 0;
                while (index < block.getStatements().size() && block.getStatement(index) != node) {
                    index++;
                }
                for (int i = index - 1; i >= 0; i--) {
                    preceding.addFirst(block.getStatement(i));
                }
            }
        }
        for (Statement statement : preceding) {
            if (reset != null && !Nodes.isInside(statement, reset)) {
                continue;
            }
            if (statement.isExpressionStmt()) {
                Expression value = statement.asExpressionStmt().getExpression();
                if (value instanceof AssignExpr assignment && same(assignment.getTarget(), declaration)) {
                    bounded = limited(assignment.getValue(), completed);
                    continue;
                }
                if (value instanceof MethodCallExpr call && timeout(call)
                        && call.getScope().filter(scope -> same(scope, declaration)).isPresent()) {
                    bounded = true;
                    continue;
                }
            }
            if (bounded && statement.findFirst(AssignExpr.class, assignment ->
                    same(assignment.getTarget(), declaration)).isPresent()) {
                bounded = false;
            }
        }
        return bounded;
    }

    private static Node reassigningLoop(MethodCallExpr wait, Node declaration) {
        Node iteration = Loops.enclosingIteration(wait).orElse(null);
        while (iteration != null && !Nodes.isInside(declaration, iteration)) {
            if (iteration.findFirst(AssignExpr.class, assignment -> same(assignment.getTarget(), declaration)).isPresent()) {
                return iteration;
            }
            iteration = Loops.enclosingIteration(iteration).orElse(null);
        }
        return null;
    }

    private static boolean same(Expression value, Node declaration) {
        return LocalTypes.findDeclaration(value).orElse(null) == declaration;
    }

    private static boolean limited(Expression source, Predicate<Expression> completed) {
        Expression value = Nodes.unwrap(source);
        if (value instanceof MethodCallExpr call) {
            return completed.test(call) || timeout(call) || READY.contains(call.getNameAsString()) && call.getArguments().size() == 1
                    && MethodCalls.isStaticCallOn(call, "java.util.concurrent.CompletableFuture");
        }
        return value.isConditionalExpr() && limited(value.asConditionalExpr().getThenExpr(), completed)
                && limited(value.asConditionalExpr().getElseExpr(), completed);
    }

    private static boolean timeout(MethodCallExpr call) {
        return call.getNameAsString().equals("orTimeout") && call.getArguments().size() == 2
                || call.getNameAsString().equals("completeOnTimeout") && call.getArguments().size() == 3;
    }
}
