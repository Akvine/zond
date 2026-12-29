package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MapNullChecks;
import ru.akvine.zond.rules.support.Nodes;

/** При отсутствующем ключе и при явной записи null метод get даёт один результат. Проверяем, важно ли различие. */
public record NullableMapEntries(MethodCallExpr check, MethodCallExpr get) {
    private static final int MAX_DEPTH = 16;

    public boolean distinguishes(Statement guard) {
        if (!get.getNameAsString().equals("get")) {
            return false;
        }
        Boolean missing = result(guard, false);
        Boolean storedNull = result(guard, true);
        return missing != null && storedNull != null && !missing.equals(storedNull);
    }

    public Boolean result(Statement statement, boolean present) {
        if (!(statement instanceof IfStmt branch)) {
            return returned(statement, present);
        }
        Boolean selected = evaluate(branch.getCondition(), present, 0);
        if (selected == null || Nodes.isInside(get, branch.getCondition())) {
            return selected;
        }
        Statement side = selected ? branch.getThenStmt() : branch.getElseStmt().orElse(null);
        if (side == null && branch.getParentNode().orElse(null) instanceof BlockStmt block) {
            for (int i = 0; i + 1 < block.getStatements().size(); i++) {
                if (block.getStatement(i) == branch) {
                    side = block.getStatement(i + 1);
                    break;
                }
            }
        }
        return returned(side, present);
    }

    public Boolean returned(Statement side, boolean present) {
        if (side instanceof BlockStmt block && block.getStatements().size() == 1) {
            side = block.getStatement(0);
        }
        return side instanceof ReturnStmt result && result.getExpression().isPresent()
                ? evaluate(result.getExpression().orElseThrow(), present, 0) : null;
    }

    public Boolean evaluate(Expression expression, boolean present, int depth) {
        if (depth >= MAX_DEPTH) {
            return null;
        }
        Expression current = Nodes.unwrap(expression);
        if (current == check || current.isNameExpr() && LocalTypes.initialExpression(current) == check) {
            return present;
        }
        if (current.isBooleanLiteralExpr()) {
            return current.asBooleanLiteralExpr().getValue();
        }
        if (current instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            Boolean value = evaluate(unary.getExpression(), present, depth + 1);
            return value == null ? null : !value;
        }
        if (current instanceof ConditionalExpr choice) {
            Boolean condition = evaluate(choice.getCondition(), present, depth + 1);
            return condition == null ? null : evaluate(condition ? choice.getThenExpr() : choice.getElseExpr(), present, depth + 1);
        }
        if (current instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.AND
                || binary.getOperator() == BinaryExpr.Operator.OR)) {
            Boolean left = evaluate(binary.getLeft(), present, depth + 1);
            if (left == null || left == (binary.getOperator() == BinaryExpr.Operator.OR)) {
                return left;
            }
            return evaluate(binary.getRight(), present, depth + 1);
        }
        return MapNullChecks.whenNull(current, get);
    }
}
