package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.Statement;

/** Позиции из IntStream.range или массива индексов. Неинициализированные ячейки содержат нули. */
public final class IndexSeries {
    public enum Fill {
        UNKNOWN, PARTIAL, COMPLETE
    }

    private IndexSeries() {
    }

    public static IterationIndex of(ForEachStmt each) {
        VariableDeclarator item = each.getVariable().getVariable(0);
        if (!item.getType().isPrimitiveType() || ConstantValues.isReassigned(item)) {
            return null;
        }
        Expression source = Nodes.unwrap(each.getIterable());
        VariableDeclarator local = LocalTypes.stableLocal(source).orElse(null);
        Expression value = local == null ? source : local.getInitializer().map(Nodes::unwrap).orElse(null);
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("toArray")
                && call.getArguments().isEmpty() && call.getScope().orElse(null) instanceof MethodCallExpr range
                && range.getNameAsString().equals("range") && range.getArguments().size() == 2
                && (LibrarySymbols.on(range, "java.util.stream.IntStream")
                || LibrarySymbols.on(range, "java.util.stream.LongStream"))
                && (local == null || LocalTypes.isolatedInitializer(value, source))) {
            return new IterationIndex(each, each.getBody(), item, true, range.getArgument(1),
                    IterationIndex.numeric(range.getArgument(0)), false);
        }
        if (local == null || !(value instanceof ArrayCreationExpr array) || array.getLevels().size() != 1
                || !array.getElementType().asString().equals("int")
                || !(each.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return null;
        }
        Expression size = array.getLevels().get(0).getDimension().map(Nodes::unwrap).orElse(null);
        Fill fill = size == null ? Fill.UNKNOWN : filledInOrder(block, local, source, size);
        if (fill == Fill.UNKNOWN) {
            return null;
        }
        return new IterationIndex(each, each.getBody(), item, true, size, 0, fill == Fill.PARTIAL);
    }

    public static Fill filledInOrder(BlockStmt block, VariableDeclarator array, Expression source, Expression size) {
        if (!Nodes.isInside(array, block)) {
            return Fill.UNKNOWN;
        }
        Fill fill = Fill.UNKNOWN;
        for (NameExpr use : block.findAll(NameExpr.class)) {
            if (use == source || !use.getNameAsString().equals(array.getNameAsString())
                    || LocalTypes.findDeclaration(use).orElse(null) != array) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof FieldAccessExpr access && access.getNameAsString().equals("length")) {
                continue;
            }
            if (fill != Fill.UNKNOWN || !Evidence.before(use, source)) {
                return Fill.UNKNOWN;
            }
            fill = setAll(use, block) ? Fill.COMPLETE : indexedWrite(use, block, array, size);
            if (fill == Fill.UNKNOWN) {
                return Fill.UNKNOWN;
            }
        }
        return fill;
    }

    public static boolean setAll(NameExpr use, BlockStmt block) {
        if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("setAll") || call.getArguments().size() != 2
                || call.getArgument(0) != use || !(call.getArgument(1) instanceof LambdaExpr action)
                || action.getParameters().size() != 1 || action.getExpressionBody().isEmpty()
                || !JavaApiTypes.staticOwner(call, "java.util.Arrays")) {
            return false;
        }
        return call.getParentNode().orElse(null) instanceof Statement invocation && invocation.isExpressionStmt()
                && invocation.getParentNode().orElse(null) == block
                && LocalTypes.findDeclaration(action.getExpressionBody().get()).orElse(null) == action.getParameter(0);
    }

    public static boolean onlyStatement(Statement body, Statement write) {
        return body == write || body instanceof BlockStmt block
                && block.getStatements().size() == 1 && block.getStatement(0) == write;
    }

    public static Fill indexedWrite(NameExpr use, BlockStmt block, VariableDeclarator array, Expression size) {
        if (!(use.getParentNode().orElse(null) instanceof ArrayAccessExpr element) || element.getName() != use
                || !(element.getParentNode().orElse(null) instanceof AssignExpr assignment)
                || assignment.getOperator() != AssignExpr.Operator.ASSIGN || assignment.getTarget() != element
                || !(assignment.getParentNode().orElse(null) instanceof Statement write) || !write.isExpressionStmt()
                || !(Nodes.enclosingLoop(write).orElse(null) instanceof ForStmt loop)
                || loop.getParentNode().orElse(null) != block || !onlyStatement(loop.getBody(), write)) {
            return Fill.UNKNOWN;
        }
        IterationIndex index = IterationIndex.of(loop);
        if (index == null || !index.ascending() || index.start() != 0
                || !index.isCounter(element.getIndex()) || !index.isCounter(assignment.getValue())) {
            return Fill.UNKNOWN;
        }
        boolean complete = index.bound() instanceof FieldAccessExpr length && length.getNameAsString().equals("length")
                && LocalTypes.findDeclaration(length.getScope()).orElse(null) == array
                || index.bound().equals(size) && index.stable(size);
        return complete ? Fill.COMPLETE : Fill.PARTIAL;
    }
}
