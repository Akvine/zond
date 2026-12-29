package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.Set;

/** Доказательство непустоты к моменту чтения коллекции. */
public record CollectionPresence(Expression list, MethodCallExpr use) {
    private static final Set<String> ADDS = Set.of("add", "addFirst", "addLast", "push");
    private static final int MAX_BRANCHES = 6;

    public boolean proven() {
        return fixedSource(list) || Guards.guardedByBranch(use, this::positive) || previouslyFilled()
                || NonEmptyLists.proven(list, use);
    }

    public static boolean fixedSource(Expression value) {
        Expression source = LocalTypes.initialExpression(value);
        if (NonEmptyLists.nonEmptyFactory(source)) {
            return true;
        }
        if (!(source instanceof MethodCallExpr call) || call.getArguments().isEmpty()) {
            return false;
        }
        String method = call.getNameAsString();
        return ((method.equals("of") && (LibrarySymbols.qualified(call, "java.util.List")
                || LibrarySymbols.qualified(call, "java.util.Set")))
                || method.equals("asList") && LibrarySymbols.qualified(call, "java.util.Arrays"))
                && NonEmptyLists.fixedSizeArguments(call);
    }

    public boolean positive(Expression test, boolean truth) {
        if (test instanceof MethodCallExpr call) {
            if (call.getArguments().isEmpty() && call.getNameAsString().equals("isEmpty")) {
                return !truth && call.getScope().filter(scope -> unchanged(scope, call, false)).isPresent();
            }
            EmptyPredicates predicate = EmptyPredicates.resolve(call);
            return predicate.sizeTest() && truth != predicate.positiveWhenEmpty()
                    && call.getArguments().size() == 1 && unchanged(call.getArgument(0), call, false);
        }
        if (!(test instanceof BinaryExpr comparison)) {
            return false;
        }
        Expression left = Nodes.unwrap(comparison.getLeft());
        Expression right = Nodes.unwrap(comparison.getRight());
        boolean reversed = right instanceof MethodCallExpr;
        if (!((reversed ? right : left) instanceof MethodCallExpr size)
                || !size.getNameAsString().equals("size") || !size.getArguments().isEmpty()
                || size.getScope().filter(scope -> unchanged(scope, test, false)).isEmpty()) {
            return false;
        }
        Long limit = ConstantOperations.number(reversed ? left : right);
        if (limit == null) {
            return false;
        }
        // При размере 0 условие не может иметь нужный результат на этом пути.
        long a = reversed ? limit : 0L;
        long b = reversed ? 0L : limit;
        return switch (comparison.getOperator()) {
            case EQUALS -> (a == b) != truth;
            case NOT_EQUALS -> (a != b) != truth;
            case GREATER -> (a > b) != truth;
            case GREATER_EQUALS -> (a >= b) != truth;
            case LESS -> (a < b) != truth;
            case LESS_EQUALS -> (a <= b) != truth;
            default -> false;
        };
    }

    public boolean unchanged(Expression source, Node proof, boolean contents) {
        return CollectionChanges.same(source, list) && CollectionChanges.unchanged(list, proof, use, contents)
                || CollectionAccessor.unchanged(source, list, proof, use);
    }

    public boolean previouslyFilled() {
        for (Node node = use; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr || node instanceof CallableDeclaration<?>) {
                return false;
            }
            if (node.getParentNode().orElse(null) instanceof BlockStmt block) {
                for (Statement earlier : block.getStatements()) {
                    if (earlier == node) {
                        break;
                    }
                    if (fills(earlier, 0)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public boolean fills(Statement statement, int depth) {
        if (depth >= MAX_BRANCHES) {
            return false;
        }
        if (statement instanceof IfStmt branch) {
            return branch.getElseStmt().isPresent() && fills(branch.getThenStmt(), depth + 1)
                    && fills(branch.getElseStmt().get(), depth + 1);
        }
        if (statement instanceof BlockStmt block) {
            return block.getStatements().stream().anyMatch(child -> fills(child, depth + 1));
        }
        if (!statement.isExpressionStmt() || !(statement.asExpressionStmt().getExpression() instanceof MethodCallExpr add)) {
            return false;
        }
        String method = add.getNameAsString();
        if (!ADDS.contains(method) && !(method.equals("addAll") && !add.getArguments().isEmpty()
                && fixedSource(add.getArgument(add.getArguments().size() - 1)))) {
            return false;
        }
        return add.getScope().filter(scope -> unchanged(scope, add, false)).isPresent();
    }
}
