package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.algorithms.LinkedPositions;

import java.util.List;
import java.util.Set;

public final class ListEdits {
    private static final Set<String> INDEX_TYPES = Set.of("int", "byte", "short", "char");

    private ListEdits() {
    }

    /** Перегрузку remove выбирает статический тип. У Collection даже remove(0) означает удаление объекта. */
    public static boolean indexed(MethodCallExpr remove) {
        if (remove.getArguments().size() != 1 || remove.getScope().isEmpty()
                || LibraryTypes.declared(remove.getScope().orElseThrow())
                .filter(type -> LibraryTypes.compatible(type, "java.util.Collection")).isPresent()) {
            return false;
        }
        Expression index = Nodes.unwrap(remove.getArgument(0));
        return index.isIntegerLiteralExpr() || index.isCharLiteralExpr()
                || LocalTypes.typeOf(index).filter(INDEX_TYPES::contains).isPresent();
    }

    public static boolean fixedIndex(MethodCallExpr call) {
        return !call.getArguments().isEmpty() && IterationBounds.nonNegative(call.getArgument(0)) >= 0;
    }

    public static boolean same(Expression left, Expression right) {
        Node first = LocalTypes.aliasRoot(left).orElse(null);
        return first != null && first == LocalTypes.aliasRoot(right).orElse(null)
                || first == null && Nodes.unwrap(left).equals(Nodes.unwrap(right));
    }

    public static boolean iteratesOver(Node iteration, Expression list) {
        return iteration instanceof ForEachStmt loop && same(list, loop.getIterable());
    }

    /** Безусловное удаление с конца через убывающий счётчик ничего не сдвигает. */
    public static boolean drainsBackwards(MethodCallExpr remove, Expression list, Node iteration) {
        if (!(iteration instanceof ForStmt loop) || loop.getUpdate().size() != 1
                || !(loop.getUpdate().get(0) instanceof UnaryExpr update)
                || update.getOperator() != UnaryExpr.Operator.POSTFIX_DECREMENT
                && update.getOperator() != UnaryExpr.Operator.PREFIX_DECREMENT
                || loop.getInitialization().size() != 1
                || !(loop.getInitialization().get(0) instanceof VariableDeclarationExpr declaration)
                || declaration.getVariables().size() != 1) {
            return false;
        }
        VariableDeclarator counter = declaration.getVariable(0);
        if (LocalTypes.findDeclaration(update.getExpression()).orElse(null) != counter
                || LocalTypes.findDeclaration(remove.getArgument(0)).orElse(null) != counter
                || !(counter.getInitializer().map(Nodes::unwrap).orElse(null) instanceof BinaryExpr start)
                || start.getOperator() != BinaryExpr.Operator.MINUS
                || IterationBounds.nonNegative(start.getRight()) != 1
                || !(Nodes.unwrap(start.getLeft()) instanceof MethodCallExpr size)
                || !size.getNameAsString().equals("size") || !size.getArguments().isEmpty()
                || size.getScope().filter(receiver -> same(receiver, list)).isEmpty()) {
            return false;
        }
        Node statement = remove.getParentNode().orElse(null);
        return statement instanceof ExpressionStmt
                && (loop.getBody() == statement || loop.getBody() instanceof BlockStmt block
                && block.getStatements().size() == 1 && block.getStatement(0) == statement);
    }

    public static boolean shiftsTail(MethodCallExpr remove, Expression list, MembershipSources.Repeated match) {
        return !drainsBackwards(remove, list, match.loop())
                && LinkedPositions.farFromTail(remove.getArgument(0), list, match.path());
    }

    public static String label(MethodCallExpr call) {
        Expression receiver = call.getScope().map(Nodes::unwrap).orElse(null);
        String owner = receiver != null && receiver.isNameExpr() ? receiver.asNameExpr().getNameAsString() + "." : "";
        List<Expression> arguments = call.getArguments();
        String shown = arguments.isEmpty() ? "" : arguments.size() == 1 && arguments.getFirst().isNameExpr()
                ? arguments.getFirst().asNameExpr().getNameAsString() : "...";
        return owner + call.getNameAsString() + "(" + shown + ")";
    }
}
