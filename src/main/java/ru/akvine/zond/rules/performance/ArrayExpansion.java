package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.IterationIndex;
import ru.akvine.zond.rules.support.IterationUse;
import ru.akvine.zond.rules.support.IterationValues;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Полная копия прежнего содержимого с добавлением порции. Удвоение ёмкости сюда не попадает. */
public record ArrayExpansion(CopyBindings bindings) {
    public enum Step {
        NONE, FIXED, BLOCK, PARAMETER
    }

    public static Step of(AssignExpr assignment) {
        Expression target = Nodes.unwrap(assignment.getTarget());
        if (!target.isNameExpr() && !target.isFieldAccessExpr()
                || LibraryTypes.declared(target).filter(type -> type.isArrayType() || type.isVarType()).isEmpty()) {
            return Step.NONE;
        }
        AccumulatorLoop loop = AccumulatorLoop.find(assignment, target).orElse(null);
        if (loop == null) {
            return Step.NONE;
        }
        ArrayExpansion expansion = new ArrayExpansion(CopyBindings.at(loop, assignment));
        Step step = expansion.classify(assignment.getValue());
        return step != Step.NONE && expansion.limitedGrowth() ? Step.NONE : step;
    }

    public Step classify(Expression expression) {
        Expression result = bindings.resolve(expression);
        if (result instanceof ArrayCreationExpr array && array.getLevels().getFirst().isPresent()) {
            Step step = array.getLevels().get(0).getDimension().map(this::growth).orElse(Step.NONE);
            if (step != Step.NONE && bindings.scope().findFirst(MethodCallExpr.class,
                    call -> copiesInto(call, array)).isPresent()) {
                return step;
            }
        }
        if (!(result instanceof MethodCallExpr call)) {
            return Step.NONE;
        }
        int count = call.getArguments().size();
        int size = switch (call.getNameAsString()) {
            case "copyOf" -> count == 2 || count == 3 ? 1 : -1;
            case "copyOfRange" -> (count == 3 || count == 4)
                    && IterationBounds.nonNegative(bindings.resolve(call.getArgument(1))) == 0 ? 2 : -1;
            default -> -1;
        };
        if (size >= 0 && JavaApiTypes.staticOwner(call, "java.util.Arrays")) {
            return bindings.original(call.getArgument(0)) ? growth(call.getArgument(size)) : Step.NONE;
        }
        CopyBindings.Forwarded helper = bindings.delegated(call);
        return helper == null ? Step.NONE : new ArrayExpansion(helper.bindings()).classify(helper.result());
    }

    public boolean copiesInto(MethodCallExpr call, ArrayCreationExpr array) {
        if (!call.getNameAsString().equals("arraycopy") || call.getArguments().size() != 5
                || !JavaApiTypes.staticOwner(call, "java.lang.System")
                || !Evidence.before(array, call) || Branches.areExclusive(call, bindings.write())
                || Nodes.isInNestedScope(call, bindings.scope()) || ConstantValues.isUnreachable(call, bindings.scope())
                || !bindings.original(call.getArgument(0)) || !length(call.getArgument(4))) {
            return false;
        }
        Expression destination = call.getArgument(2);
        // Либо новый массив временно хранится отдельно, либо старый сохранён до присваивания.
        return bindings.resolve(destination) == array && (bindings.scope() != bindings.loop().iteration()
                || Evidence.before(call, bindings.write()))
                || bindings.loop().refersTo(destination) && Evidence.before(bindings.write(), call)
                && !bindings.loop().refersTo(call.getArgument(0))
                && Evidence.before(bindings.resolve(call.getArgument(0)), bindings.write());
    }

    public Step growth(Expression expression) {
        Expression size = bindings.resolve(expression);
        if (size instanceof BinaryExpr plus && plus.getOperator() == BinaryExpr.Operator.PLUS) {
            return sum(plus.getLeft(), plus.getRight());
        }
        if (size instanceof MethodCallExpr add && add.getArguments().size() == 2
                && add.getNameAsString().equals("addExact") && JavaApiTypes.staticOwner(add, "java.lang.Math")) {
            return sum(add.getArgument(0), add.getArgument(1));
        }
        return Step.NONE;
    }

    public Step sum(Expression first, Expression second) {
        if (length(first) || equalsLength(first)) {
            return increment(second);
        }
        return length(second) || equalsLength(second) ? increment(first) : Step.NONE;
    }

    public boolean length(Expression expression) {
        return bindings.resolve(expression) instanceof FieldAccessExpr access
                && access.getNameAsString().equals("length") && bindings.original(access.getScope());
    }

    public boolean equalsLength(Expression position) {
        Node source = LocalTypes.findDeclaration(bindings.resolve(position)).orElse(null);
        if (source == null) {
            return false;
        }
        return Guards.guardedByBranch(bindings.write(), (guard, truth) ->
                guard instanceof BinaryExpr compare && Nodes.isInside(guard, bindings.loop().iteration())
                        && compare.getOperator() == (truth ? BinaryExpr.Operator.EQUALS : BinaryExpr.Operator.NOT_EQUALS)
                        && (length(compare.getLeft()) && LocalTypes.findDeclaration(compare.getRight()).orElse(null) == source
                        || length(compare.getRight()) && LocalTypes.findDeclaration(compare.getLeft()).orElse(null) == source));
    }

    public Step increment(Expression expression) {
        Expression step = bindings.resolve(expression);
        if (IterationBounds.nonNegative(step) > 0) {
            return Step.FIXED;
        }
        if (step instanceof FieldAccessExpr block && block.getNameAsString().equals("length")) {
            Expression other = bindings.resolve(block.getScope());
            if (!bindings.original(other) && !AccumulatorLoop.isKnownEmpty(other)
                    && (other.isNameExpr() || other.isFieldAccessExpr() || other.isArrayCreationExpr())) {
                return Step.BLOCK;
            }
        }
        if (LocalTypes.findDeclaration(step).orElse(null) instanceof Parameter parameter
                && !ConstantValues.isReassigned(parameter)
                && Set.of("int", "short", "byte").contains(parameter.getTypeAsString())) {
            return Step.PARAMETER;
        }
        return Step.NONE;
    }

    /** Размер растёт. Равенство с неизменной величиной или убывающим индексом возможно только один раз. */
    public boolean limitedGrowth() {
        return Guards.guardedByBranch(bindings.write(), (guard, truth) -> {
            if (!(guard instanceof BinaryExpr test) || !Nodes.isInside(guard, bindings.loop().iteration())) {
                return false;
            }
            boolean onLeft = length(test.getLeft());
            if (!onLeft && !length(test.getRight())) {
                return false;
            }
            Expression value = bindings.resolve(onLeft ? test.getRight() : test.getLeft());
            if (test.getOperator() == (truth ? BinaryExpr.Operator.EQUALS : BinaryExpr.Operator.NOT_EQUALS)) {
                if (IterationBounds.nonNegative(value) >= 0 || IterationValues.fixed(bindings.loop().iteration(), value) != null) {
                    return true;
                }
                Node declaration = LocalTypes.findDeclaration(value).orElse(null);
                if (declaration instanceof Parameter && !Nodes.isInside(declaration, bindings.loop().iteration())
                        && !ConstantValues.isReassigned(declaration)) {
                    return true;
                }
                IterationIndex index = IterationIndex.of(bindings.loop().iteration());
                return index != null && !index.ascending() && index.isCounter(value);
            }
            BinaryExpr.Operator lower = onLeft ? BinaryExpr.Operator.GREATER_EQUALS : BinaryExpr.Operator.LESS_EQUALS;
            BinaryExpr.Operator upper = onLeft ? BinaryExpr.Operator.LESS : BinaryExpr.Operator.GREATER;
            return (test.getOperator() == (truth ? lower : upper))
                    && emptyAtEntry() && IterationValues.count(bindings.loop().iteration(),
                    IterationIndex.of(bindings.loop().iteration()), value);
        });
    }

    /** Неизменившаяся нулевая длина не может достигнуть числа элементов ненулевого входа. */
    public boolean emptyAtEntry() {
        return bindings.loop().declaration() instanceof VariableDeclarator local
                && bindings.loop().iteration().getParentNode().orElse(null) instanceof BlockStmt block
                && Nodes.isInside(local, block) && local.getInitializer().filter(AccumulatorLoop::isKnownEmpty).isPresent()
                && IterationUse.onlyWrite(block, local) == bindings.write();
    }
}
