package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** В отличие от allOf, для anyOf достаточно одного завершившегося участника, в том числе с ошибкой. */
public final class CompletionGroups {
    public enum State {
        DONE, LIMITED, EMPTY_RACE, UNKNOWN
    }

    private static final Set<String> COMPLETED = Set.of("completedFuture", "failedFuture", "completedStage", "failedStage");
    private static final Set<String> SIGNS = Set.of("complete", "completeExceptionally", "cancel", "obtrudeValue", "obtrudeException");
    private static final int MAX_LINKS = 12;
    private int remaining = 256;

    private CompletionGroups() {
    }

    public static State at(Expression expression, MethodCallExpr use) {
        return new CompletionGroups().state(expression, use, 0);
    }

    public static boolean finite(State state) {
        return state == State.DONE || state == State.LIMITED;
    }

    private State state(Expression expression, MethodCallExpr use, int depth) {
        if (depth > MAX_LINKS || --remaining < 0) {
            return State.UNKNOWN;
        }
        Expression current = Nodes.unwrap(expression);
        Expression value = LocalTypes.initialExpression(current);
        if (current.isNameExpr()) {
            Node declared = LocalTypes.aliasRoot(current).orElse(null);
            if (declared != null && !ConstantValues.isReassigned(declared) && (depth > 0
                    || "CompletableFuture".equals(LocalTypes.declaredType(declared).orElse(""))
                    || value instanceof MethodCallExpr factory && FutureInputs.factory(factory))) {
                State signalled = signalled(declared, use);
                if (signalled == State.DONE) {
                    return State.DONE;
                }
                if (signalled == State.LIMITED) {
                    return State.LIMITED;
                }
            }
        }
        if (!(value instanceof MethodCallExpr call)) {
            return State.UNKNOWN;
        }
        if (COMPLETED.contains(call.getNameAsString()) && FutureInputs.factory(call)) {
            return State.DONE;
        }
        if (deadline(call)) {
            return State.LIMITED;
        }
        if (Evidence.named(call, "copy", "toCompletableFuture", "minimalCompletionStage")
                && call.getArguments().isEmpty() && call.getScope().isPresent()) {
            return state(call.getScope().get(), call, depth + 1);
        }
        if (!Evidence.named(call, "allOf", "anyOf") || !FutureInputs.factory(call)) {
            return State.UNKNOWN;
        }
        List<Expression> members = FutureInputs.arguments(call).orElse(null);
        if (members == null) {
            return State.UNKNOWN;
        }
        boolean any = Evidence.named(call, "anyOf");
        if (members.isEmpty()) {
            return any ? State.EMPTY_RACE : State.DONE;
        }
        boolean expires = false;
        for (Expression member : members) {
            State child = state(member, use, depth + 1);
            if (any && child == State.DONE) {
                return State.DONE;
            }
            if (!any && !finite(child)) {
                return State.UNKNOWN;
            }
            expires |= child == State.LIMITED;
        }
        if (expires) {
            return State.LIMITED;
        }
        return any ? State.UNKNOWN : State.DONE;
    }

    private State signalled(Node declared, MethodCallExpr use) {
        if (!(declared instanceof VariableDeclarator) && !(declared instanceof Parameter)) {
            return State.UNKNOWN;
        }
        Node scope = Nodes.enclosingCallable(use).orElse(null);
        State result = State.UNKNOWN;
        for (Node node = use; node != null && node != scope; node = node.getParentNode().orElse(null)) {
            if (!(node.getParentNode().orElse(null) instanceof BlockStmt block)) {
                continue;
            }
            for (Statement statement : block.getStatements()) {
                if (statement == node) {
                    break;
                }
                if (!statement.isExpressionStmt()
                        || !(statement.asExpressionStmt().getExpression() instanceof MethodCallExpr call)
                        || !SIGNS.contains(call.getNameAsString()) && !deadline(call)
                        || call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) != declared) {
                    continue;
                }
                if (deadline(call)) {
                    result = State.LIMITED;
                } else {
                    return State.DONE;
                }
            }
        }
        return result;
    }

    private boolean deadline(MethodCallExpr call) {
        return Evidence.named(call, "orTimeout") && call.getArguments().size() == 2
                || Evidence.named(call, "completeOnTimeout") && call.getArguments().size() == 3;
    }
}
