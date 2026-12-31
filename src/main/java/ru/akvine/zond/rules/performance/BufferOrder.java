package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.IterationIndex;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Движение индекса относительно длины текста. Вставка на текущей границе не переносит накопленный префикс. */
public final class BufferOrder {
    private static final Set<String> WRITES = Set.of("append", "appendCodePoint", "insert", "setLength",
            "delete", "deleteCharAt", "replace");

    private BufferOrder() {
    }

    public static boolean reference(MethodCallExpr operation, Node target) {
        Expression buffer = Snapshot.receiver(operation);
        return buffer != null && LocalTypes.findDeclaration(buffer).orElse(null) == target;
    }

    public static boolean growing(AccumulatorLoop scope, BufferEdit edit, Node entry) {
        if (cleared(scope, edit, entry)) {
            return false;
        }
        if (edit.insertion()) {
            return !followsEnd(scope, edit, entry);
        }
        return !reverse(scope, edit, entry)
                && (!smallSeed(scope, entry) || scope.hasCall(Set.of("append", "insert", "appendCodePoint"),
                call -> reference(call, scope.declaration())));
    }

    public static boolean cleared(AccumulatorLoop scope, BufferEdit edit, Node entry) {
        return scope.hasCall(WRITES, call -> reset(call, scope, edit, entry));
    }

    public static boolean reset(MethodCallExpr call, AccumulatorLoop scope, BufferEdit edit, Node entry) {
        if (call == edit.call() || !reference(call, scope.declaration())) {
            return false;
        }
        if (call.getNameAsString().equals("setLength") && call.getArguments().size() == 1) {
            return IterationBounds.nonNegative(call.getArgument(0)) >= 0
                    && !Branches.isConditionalBefore(call, entry);
        }
        if (call.getNameAsString().equals("delete") && call.getArguments().size() == 2) {
            Expression receiver = Snapshot.receiver(call);
            return IterationBounds.nonNegative(call.getArgument(0)) == 0
                    && BufferEdit.length(call.getArgument(1), receiver) && !Branches.isConditionalBefore(call, entry);
        }
        return edit.insertion() && call.getNameAsString().equals("deleteCharAt") && call.getArguments().size() == 1
                && insertsOne(edit) && BufferPosition.of(call.getArgument(0)).atTail(Snapshot.receiver(call))
                && !Branches.isConditionalBefore(call, entry)
                && !scope.hasCall(WRITES, other -> other != call && other != edit.call()
                && reference(other, scope.declaration()));
    }

    public static boolean smallSeed(AccumulatorLoop scope, Node entry) {
        if (!(scope.declaration() instanceof VariableDeclarator local)
                || !(local.getInitializer().orElse(null) instanceof ObjectCreationExpr seed)
                || !(local.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || ConstantValues.isReassigned(local)) {
            return false;
        }
        boolean small = seed.getArguments().isEmpty() || seed.getArguments().size() == 1
                && (LocalTypes.typeOf(seed.getArgument(0)).filter("int"::equals).isPresent()
                || ConstantValues.evaluate(seed.getArgument(0)).filter(String.class::isInstance)
                .map(String.class::cast).map(String::length).filter(IterationBounds::isSmallBound).isPresent());
        if (!small) {
            return false;
        }
        return Nodes.localBindingScope(local).filter(block -> block.findFirst(MethodCallExpr.class, change ->
                WRITES.contains(change.getNameAsString()) && Evidence.between(local, change, entry)
                        && reference(change, local)).isEmpty()).isPresent();
    }

    public static boolean insertsOne(BufferEdit edit) {
        return edit.call().getNameAsString().equals("insert") && edit.call().getArguments().size() == 2
                && oneCharacter(edit.call().getArgument(1));
    }

    public static boolean followsEnd(AccumulatorLoop scope, BufferEdit edit, Node entry) {
        if (edit.cost() != BufferEdit.Cost.POSSIBLE || entry != edit.call() || !insertsOne(edit)
                || !smallSeed(scope, entry)
                || scope.hasCall(WRITES, call -> call != edit.call() && reference(call, scope.declaration()))) {
            return false;
        }
        IterationIndex index = IterationIndex.of(scope.iteration());
        if (index != null && index.ascending() && index.isCounter(edit.index())) {
            return !Branches.isConditionalWithin(edit.call(), index.body());
        }
        return advancesOnce(scope.iteration(), edit);
    }

    public static boolean advancesOnce(Node loop, BufferEdit edit) {
        UnaryExpr inline = edit.index() instanceof UnaryExpr update ? update : null;
        Expression cursor = inline == null ? edit.index() : inline.getExpression();
        if (!(LocalTypes.findDeclaration(cursor).orElse(null) instanceof VariableDeclarator counter)
                || !(counter.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || Nodes.isInside(counter, loop) || !counter.getTypeAsString().equals("int")) {
            return false;
        }
        UnaryExpr step = inline != null ? inline : loop.findFirst(UnaryExpr.class, change ->
                change.getOperator() == UnaryExpr.Operator.POSTFIX_INCREMENT
                        && LocalTypes.findDeclaration(change.getExpression()).orElse(null) == counter).orElse(null);
        return step != null && step.getOperator() == UnaryExpr.Operator.POSTFIX_INCREMENT
                && !IterationIndex.writesCounter(loop, counter, step)
                && (inline != null || step.getParentNode().orElse(null) instanceof ExpressionStmt
                && !Branches.isConditionalBefore(step, edit.call())
                && loop.findFirst(ContinueStmt.class).isEmpty());
    }

    public static boolean oneCharacter(Expression value) {
        return value.isCharLiteralExpr() || LocalTypes.typeOf(value).filter("char"::equals).isPresent()
                || ConstantValues.evaluate(value).filter(String.class::isInstance)
                .map(String.class::cast).filter(text -> text.length() == 1).isPresent();
    }

    public static boolean reverse(AccumulatorLoop scope, BufferEdit edit, Node entry) {
        if (!(scope.iteration() instanceof ForStmt loop) || entry != edit.call()
                || !edit.call().getNameAsString().equals("deleteCharAt")
                || loop.getUpdate().size() != 1 || !(loop.getUpdate().get(0) instanceof UnaryExpr update)
                || !(update.getOperator() == UnaryExpr.Operator.POSTFIX_DECREMENT
                || update.getOperator() == UnaryExpr.Operator.PREFIX_DECREMENT)
                || !(LocalTypes.findDeclaration(edit.index()).orElse(null) instanceof VariableDeclarator index)
                || LocalTypes.findDeclaration(update.getExpression()).orElse(null) != index
                || !(index.getInitializer().orElse(null) instanceof BinaryExpr start)
                || start.getOperator() != BinaryExpr.Operator.MINUS || !BufferEdit.length(start.getLeft(), edit.receiver())
                || IterationBounds.nonNegative(start.getRight()) < 1) {
            return false;
        }
        return !Branches.isConditionalWithin(entry, loop.getBody()) && !IterationIndex.writesCounter(loop.getBody(), index, null)
                && !scope.hasCall(WRITES, call -> call != edit.call() && reference(call, scope.declaration()))
                && loop.getBody().findFirst(ContinueStmt.class).isEmpty();
    }
}
