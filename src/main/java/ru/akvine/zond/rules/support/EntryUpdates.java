package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.Statement;

/** Один setValue на каждую запись карты, без фильтра и выхода из цикла. */
public final class EntryUpdates {
    private EntryUpdates() {
    }

    public static Expression value(ForEachStmt loop) {
        return value(loop.getBody(), loop.getVariable().getVariable(0));
    }

    public static Expression value(Expression callback) {
        if (LocalTypes.initialExpression(callback) instanceof LambdaExpr lambda && lambda.getParameters().size() == 1) {
            return value(lambda.getBody(), lambda.getParameter(0));
        }
        return null;
    }

    public static Expression value(Statement body, Node entry) {
        if (body instanceof BlockStmt block && block.getStatements().size() == 1) {
            body = block.getStatement(0);
        }
        if (!body.isExpressionStmt() || !(body.asExpressionStmt().getExpression() instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("setValue") || call.getArguments().size() != 1
                || call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) != entry) {
            return null;
        }
        Expression value = call.getArgument(0);
        return value.findFirst(NameExpr.class, name -> LocalTypes.findDeclaration(name).orElse(null) == entry).isPresent()
                ? null : value;
    }
}
