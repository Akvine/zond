package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Точная последовательность add и clear для локального списка до передачи его в batchUpdate. */
public final class JdbcLocalBatch {
    private static final Set<String> LISTS = Set.of("ArrayList", "LinkedList");

    private JdbcLocalBatch() {
    }

    public static Optional<List<Expression>> collect(Expression source, MethodCallExpr batch) {
        if (!(Nodes.unwrap(source) instanceof NameExpr name)) {
            return Optional.empty();
        }
        VariableDeclarator local = LocalTypes.stableLocal(name).orElse(null);
        if (local == null || local.getInitializer().filter(JdbcLocalBatch::emptyList).isEmpty()) {
            return Optional.empty();
        }
        BlockStmt block = local.findAncestor(BlockStmt.class).orElse(null);
        Statement statement = batch.findAncestor(Statement.class).orElse(null);
        if (block == null || statement == null || statement.getParentNode().orElse(null) != block
                || Nodes.isInNestedScope(name, block)) {
            return Optional.empty();
        }
        List<Expression> rows = new ArrayList<>();
        for (NameExpr use : block.findAll(NameExpr.class, item -> item.getNameAsString().equals(name.getNameAsString()))) {
            if (use == name) {
                return Optional.of(List.copyOf(rows));
            }
            if (LocalTypes.findDeclaration(use).orElse(null) != local) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || call.getScope().orElse(null) != use
                    || !(call.getParentNode().orElse(null) instanceof ExpressionStmt change)
                    || change.getParentNode().orElse(null) != block || !Evidence.before(change, statement)) {
                return Optional.empty();
            }
            if (call.getNameAsString().equals("add") && call.getArguments().size() == 1) {
                rows.add(call.getArgument(0));
            } else if (call.getNameAsString().equals("clear") && call.getArguments().isEmpty()) {
                rows.clear();
            } else {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private static boolean emptyList(Expression initializer) {
        if (!(Nodes.unwrap(initializer) instanceof ObjectCreationExpr object)
                || object.getAnonymousClassBody().isPresent() || !LISTS.contains(object.getType().getNameAsString())) {
            return false;
        }
        return object.getArguments().isEmpty() || object.getArguments().size() == 1
                && object.getType().getNameAsString().equals("ArrayList")
                && LocalTypes.typeOf(object.getArgument(0)).filter("int"::equals).isPresent();
    }
}
