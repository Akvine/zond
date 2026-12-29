package ru.akvine.zond.rules.support.identifiers;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PropertyAccess;

/** Чтение поля, компонента записи или свойства через геттер, включая устойчивые локальные ссылки. */
public record IdentifierAccess(Expression value, Expression receiver, IdentifierName name) {
    public static IdentifierAccess read(Expression expression) {
        Expression value = LocalTypes.initialExpression(expression);
        Expression receiver;
        String property;
        if (value instanceof MethodCallExpr call && call.getArguments().isEmpty() && call.getScope().isPresent()) {
            property = PropertyAccess.readProperty(call).orElseGet(call::getNameAsString);
            receiver = Nodes.unwrap(call.getScope().orElseThrow());
        } else if (value instanceof FieldAccessExpr access) {
            property = access.getNameAsString();
            receiver = Nodes.unwrap(access.getScope());
        } else {
            return null;
        }
        IdentifierName name = IdentifierName.of(property).orElse(null);
        return name == null ? null : new IdentifierAccess(value, receiver, name);
    }
}
