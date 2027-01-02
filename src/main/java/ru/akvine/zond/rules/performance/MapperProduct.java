package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MapperFactories;
import ru.akvine.zond.rules.support.Nodes;

/** Построитель возвращает новый экземпляр по контракту. Повторяемость проверяется у его вызывающих методов. */
public final class MapperProduct {
    private MapperProduct() {
    }

    public static boolean returnedByBuilder(MethodDeclaration method, Expression creation) {
        if (!method.getNameAsString().equals("build") || !method.getParameters().isEmpty()
                || method.getBody().isEmpty() || !producesMapper(method)) {
            return false;
        }
        Node value = creation;
        while (value.getParentNode().orElse(null) instanceof Expression parent
                && (parent.isConditionalExpr() || parent.isEnclosedExpr() || parent.isCastExpr())) {
            value = parent;
        }
        Node target = value.getParentNode().orElse(null);
        if (target instanceof ReturnStmt) {
            return true;
        }
        Node local = target instanceof AssignExpr assignment && assignment.getValue() == value
                ? LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) : target;
        if (!(local instanceof VariableDeclarator variable)
                || variable.getParentNode().filter(VariableDeclarationExpr.class::isInstance)
                .isEmpty()) {
            return false;
        }
        return method.findFirst(ReturnStmt.class, statement -> statement.getExpression().map(MapperProduct::uncast)
                .filter(result -> LocalTypes.findDeclaration(result).orElse(null) == variable).isPresent()).isPresent()
                && method.findFirst(MethodCallExpr.class, call -> call.getScope()
                .filter(receiver -> LocalTypes.findDeclaration(receiver).orElse(null) == variable)
                .filter(receiver -> processesData(call.getNameAsString())).isPresent()).isEmpty();
    }

    public static Expression uncast(Expression result) {
        Expression value = Nodes.unwrap(result);
        while (value.isCastExpr()) {
            value = Nodes.unwrap(value.asCastExpr().getExpression());
        }
        return value;
    }

    public static boolean producesMapper(MethodDeclaration method) {
        String result = LocalTypes.typeName(method.getType());
        return MapperFactories.supported(result) || method.getTypeParameters().stream()
                .filter(type -> type.getNameAsString().equals(result)).flatMap(type -> type.getTypeBound().stream())
                .anyMatch(bound -> MapperFactories.supported(bound.getNameAsString()));
    }

    public static boolean processesData(String name) {
        return name.startsWith("read") || name.startsWith("write") || name.startsWith("convert")
                || name.equals("treeToValue") || name.equals("valueToTree")
                || name.equals("fromJson") || name.equals("toJson");
    }
}
