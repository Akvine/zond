package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

import java.util.Set;

/** Разные присваивания одной переменной не означают, что в карте сохранён тот же объект. */
public final class StoredIdentity {
    private final Node target;
    private final MethodCallExpr storage;
    private ReachingDefinitions reaching;

    public StoredIdentity(Node target, MethodCallExpr storage) {
        this.target = target;
        this.storage = storage;
    }

    public boolean same(Expression value) {
        if (ReferenceOrigins.declaration(value) != target) {
            return false;
        }
        if (!ConstantValues.isReassigned(target)) {
            return true;
        }
        Expression key = ReferenceOrigins.unwrap(storage.getArgument(0));
        Node method = Nodes.enclosingCallable(key).orElse(null);
        if (method == null || !(key instanceof NameExpr use) || !(value instanceof NameExpr other)
                || Nodes.enclosingCallable(value).orElse(null) != method) {
            return false;
        }
        if (reaching == null) {
            reaching = ReachingDefinitions.of(method);
        }
        Set<Node> atKey = reaching.definitionsOf(use).orElse(Set.of());
        Set<Node> atValue = reaching.definitionsOf(other).orElse(Set.of());
        return atKey.size() == 1 && atValue.size() == 1 && atKey.iterator().next() == atValue.iterator().next();
    }

    public Expression selected(ConditionalExpr conditional) {
        Expression condition = Nodes.unwrap(conditional.getCondition());
        if (condition instanceof BinaryExpr relation
                && (relation.getOperator() == BinaryExpr.Operator.NOT_EQUALS
                || relation.getOperator() == BinaryExpr.Operator.EQUALS)
                && (relation.getLeft().isNullLiteralExpr() && same(relation.getRight())
                || relation.getRight().isNullLiteralExpr() && same(relation.getLeft()))) {
            // Нулевой ключ сам по себе не имеет объекта, подлежащего сборке.
            return relation.getOperator() == BinaryExpr.Operator.NOT_EQUALS
                    ? conditional.getThenExpr() : conditional.getElseExpr();
        }
        return ConstantValues.condition(condition)
                .map(truth -> truth ? conditional.getThenExpr() : conditional.getElseExpr()).orElse(null);
    }

    public static boolean copiesArray(MethodCallExpr factory) {
        if (factory.getArguments().size() != 1 || factory.getTypeArguments().isPresent()) {
            return false;
        }
        Expression argument = Nodes.unwrap(factory.getArgument(0));
        Type type = argument.isCastExpr() ? argument.asCastExpr().getType() : LibraryTypes.declared(argument).orElse(null);
        return type != null && type.isArrayType() && !type.asArrayType().getComponentType().isPrimitiveType();
    }
}
