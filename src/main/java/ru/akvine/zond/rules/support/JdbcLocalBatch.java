package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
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

    /** add сохраняет ссылку, имевшуюся на момент вызова. Последующее переприсваивание не меняет длину строки. */
    public static Optional<Expression> arrayAt(Expression value) {
        return resolveArray(value, null);
    }

    /** Для типа недостаточно знать длину. Содержимое исходного массива могло измениться после add. */
    public static Optional<Expression> unchangedArrayAt(Expression value, MethodCallExpr batch) {
        return resolveArray(value, batch);
    }

    private static Optional<Expression> resolveArray(Expression value, MethodCallExpr batch) {
        if (!(value instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator variable)
                || !variable.getType().isArrayType()
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || !(variable.findAncestor(ExpressionStmt.class).flatMap(Node::getParentNode).orElse(null)
                instanceof BlockStmt block)
                || name.findAncestor(BlockStmt.class).orElse(null) != block) {
            return Optional.empty();
        }
        Expression current = variable.getInitializer().orElse(null);
        boolean captured = false;
        for (NameExpr read : block.findAll(NameExpr.class)) {
            if (read == name) {
                captured = true;
                if (batch == null) {
                    break;
                }
                continue;
            }
            if (!read.getNameAsString().equals(name.getNameAsString())
                    || LocalTypes.findDeclaration(read).orElse(null) != variable) {
                continue;
            }
            if (captured && Evidence.before(batch, read)) {
                break;
            }
            if (read.getParentNode().orElse(null) instanceof AssignExpr assignment && assignment.getTarget() == read
                    && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                    && assignment.getParentNode().orElse(null) instanceof ExpressionStmt change
                    && change.getParentNode().orElse(null) == block) {
                if (captured) {
                    // Присваивание с чтением прежней ссылки справа может изменить прежние элементы.
                    if (assignment.getValue().findFirst(NameExpr.class, reference ->
                            reference.getNameAsString().equals(name.getNameAsString())).isPresent()) {
                        return Optional.empty();
                    }
                    break;
                }
                current = assignment.getValue();
            } else if (batch != null || read.getParentNode().orElse(null) instanceof AssignExpr write
                    && write.getTarget() == read) {
                current = null;
            }
        }
        return captured ? Optional.ofNullable(current).map(Nodes::unwrap)
                .filter(item -> item.isArrayCreationExpr() || item.isArrayInitializerExpr()) : Optional.empty();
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
