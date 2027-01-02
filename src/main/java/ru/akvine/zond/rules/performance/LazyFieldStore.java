package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

/** Проверка, создание и сохранение одного значения при промахе в поле. */
public record LazyFieldStore(VariableDeclarator field, AssignExpr write, MethodDeclaration method) {
    public static LazyFieldStore of(Expression creation) {
        Node parent = creation.getParentNode().orElse(null);
        VariableDeclarator product;
        if (parent instanceof AssignExpr assignment && assignment.getValue() == creation
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            product = variable(assignment.getTarget());
        } else if (parent instanceof VariableDeclarator local && local.getInitializer().orElse(null) == creation) {
            product = local;
        } else {
            return null;
        }
        if (product == null || !(Nodes.invocationOwner(creation).orElse(null) instanceof MethodDeclaration method)) {
            return null;
        }
        for (Node node = parent; node != null && node != method; node = node.getParentNode().orElse(null)) {
            if (!(node instanceof IfStmt guard) || !Nodes.isInside(creation, guard.getThenStmt())) {
                continue;
            }
            VariableDeclarator tested = checkedVariable(guard);
            if (tested == null) {
                continue;
            }
            VariableDeclarator field = source(tested, guard, method);
            if (field == null || !(field.getParentNode().orElse(null) instanceof FieldDeclaration declaration)
                    || !declaration.isPrivate() || declaration.getParentNode().orElse(null) != method.getParentNode().orElse(null)
                    || Loops.enclosingIteration(creation).filter(loop -> Nodes.isInside(loop, guard)).isPresent()) {
                continue;
            }
            if (product == field && parent instanceof AssignExpr write) {
                return new LazyFieldStore(field, write, method);
            }
            if (product.getParentNode().orElse(null) instanceof FieldDeclaration) {
                continue;
            }
            AssignExpr write = storeAfter(creation, product, field, guard);
            if (write != null) {
                return new LazyFieldStore(field, write, method);
            }
        }
        return null;
    }

    private static VariableDeclarator checkedVariable(IfStmt guard) {
        if (!(Nodes.unwrap(guard.getCondition()) instanceof BinaryExpr test)
                || test.getOperator() != BinaryExpr.Operator.EQUALS) {
            return null;
        }
        if (Nodes.unwrap(test.getRight()).isNullLiteralExpr()) {
            return variable(test.getLeft());
        }
        return Nodes.unwrap(test.getLeft()).isNullLiteralExpr() ? variable(test.getRight()) : null;
    }

    public static VariableDeclarator variable(Expression value) {
        Node declaration = LocalTypes.findDeclaration(value).orElse(null);
        return declaration instanceof VariableDeclarator variable ? variable : null;
    }

    /** Последнее чтение перед повторной проверкой под блокировкой может отличаться от инициализатора. */
    private static VariableDeclarator source(VariableDeclarator tested, IfStmt guard, MethodDeclaration method) {
        if (tested.getParentNode().orElse(null) instanceof FieldDeclaration) {
            return tested;
        }
        Expression read = tested.getInitializer().orElse(null);
        for (AssignExpr other : method.findAll(AssignExpr.class)) {
            if (!Evidence.before(other, guard) || variable(other.getTarget()) != tested) {
                continue;
            }
            read = other.getOperator() == AssignExpr.Operator.ASSIGN && siblingBefore(other, guard)
                    ? other.getValue() : null;
        }
        Node loop = Loops.enclosingIteration(guard).orElse(null);
        if (read == null || loop != null && !Nodes.isInside(read, loop)) {
            return null;
        }
        return variable(read);
    }

    private static boolean siblingBefore(AssignExpr write, IfStmt guard) {
        Node parent = write.getParentNode().orElse(null);
        return parent instanceof Statement statement && statement.isExpressionStmt()
                && parent.getParentNode().orElse(null) instanceof BlockStmt block
                && guard.getParentNode().orElse(null) == block;
    }

    /** Запись должна следовать на том же пути, без дополнительного условия или раннего выхода. */
    private static AssignExpr storeAfter(Expression creation, VariableDeclarator product,
                                         VariableDeclarator field, IfStmt guard) {
        for (Node child = creation; child != null && child != guard; child = child.getParentNode().orElse(null)) {
            if (!(child.getParentNode().orElse(null) instanceof BlockStmt block)) {
                continue;
            }
            for (Statement next : block.getStatements()) {
                if (!Evidence.before(child, next)) {
                    continue;
                }
                if (next.isExpressionStmt() && next.asExpressionStmt().getExpression() instanceof AssignExpr write
                        && write.getOperator() == AssignExpr.Operator.ASSIGN && variable(write.getTarget()) == field
                        && variable(write.getValue()) == product) {
                    return write;
                }
                if (next.findFirst(ReturnStmt.class).isPresent() || next.findFirst(BreakStmt.class).isPresent()
                        || next.findFirst(ContinueStmt.class).isPresent()
                        || next.findFirst(AssignExpr.class, other -> variable(other.getTarget()) == product).isPresent()) {
                    return null;
                }
            }
        }
        return null;
    }
}
