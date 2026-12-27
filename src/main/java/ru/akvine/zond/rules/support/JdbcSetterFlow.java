package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;

/** Проверка повторного использования PreparedStatement при выполнении setValues для конкретных строк пакета. */
public final class JdbcSetterFlow {
    private static final String CLEAR = "clearParameters";
    private static final int MAX_ROWS = 64;
    private static final int MAX_DEPTH = 32;

    private final JdbcBatchSetter setter;
    private final Map<Expression, String> positions = new IdentityHashMap<>();
    private final Map<String, BoundValue> previous = new HashMap<>();
    private boolean cleared;
    private boolean supported = true;

    public JdbcSetterFlow(JdbcBatchSetter setter) {
        this.setter = setter;
    }

    public void binding(MethodCallExpr call, String key) {
        if (!(call.getParentNode().orElse(null) instanceof ExpressionStmt)) {
            supported = false;
        }
        positions.put(call, key);
    }

    public void reset(MethodCallExpr call) {
        binding(call, CLEAR);
    }

    public void check(MethodCallExpr batch, Set<String> expected, BiConsumer<Node, String> report) {
        if (!supported || positions.isEmpty() || setter.body().findFirst(IfStmt.class).isEmpty()
                || ConstantValues.isReassigned(setter.row())) {
            return;
        }
        List<Expression> rows = setter.indexed() ? List.of() : JdbcBatchValues.rows(batch).orElse(List.of());
        int count = setter.indexed() ? setter.size().orElse(0) : rows.size();
        for (int index = 0; index < Math.min(MAX_ROWS, count); index++) {
            ConstantEvaluator evaluator = setter.indexed() ? ConstantEvaluator.indexed(setter.row(), index)
                    : ConstantEvaluator.forArgument(setter.row(), rows.get(index)).orElse(null);
            if (evaluator == null) {
                return;
            }
            Map<String, BoundValue> written = new HashMap<>();
            if (walk(setter.body(), evaluator, written, 0) == Exit.UNKNOWN) {
                return;
            }
            for (String key : expected) {
                if (written.containsKey(key)) {
                    continue;
                }
                BoundValue old = previous.get(key);
                if (old == null || old.changesWith(evaluator)) {
                    report.accept(setter.site(), "В строке " + (index + 1)
                            + " пакета не задан параметр " + key + ". " + explanation(old));
                    return;
                }
            }
            previous.putAll(written);
        }
    }

    private String explanation(BoundValue old) {
        if (old != null) {
            return "Выражение зависит от строки. Драйвер может повторить значение предыдущей строки.";
        }
        return cleared ? "Значения сброшены методом clearParameters()." : "Для него ещё не было значения.";
    }

    private Exit walk(Statement statement, ConstantEvaluator evaluator, Map<String, BoundValue> written, int depth) {
        if (depth > MAX_DEPTH) {
            return Exit.UNKNOWN;
        }
        if (statement instanceof BlockStmt block) {
            for (Statement nested : block.getStatements()) {
                Exit result = walk(nested, evaluator, written, depth + 1);
                if (result != Exit.CONTINUE) {
                    return result;
                }
            }
            return Exit.CONTINUE;
        }
        if (statement instanceof IfStmt branch) {
            Optional<Boolean> condition = evaluator.condition(branch.getCondition());
            if (condition.isEmpty()) {
                return Exit.UNKNOWN;
            }
            Statement selected = condition.get() ? branch.getThenStmt() : branch.getElseStmt().orElse(null);
            return selected == null ? Exit.CONTINUE : walk(selected, evaluator, written, depth + 1);
        }
        if (statement.isReturnStmt()) {
            return Exit.RETURN;
        }
        if (statement instanceof ExpressionStmt step) {
            Expression expression = step.getExpression();
            String key = positions.get(expression);
            if (CLEAR.equals(key)) {
                previous.clear();
                written.clear();
                cleared = true;
            } else if (key != null) {
                written.put(key, new BoundValue(expression.asMethodCallExpr(), evaluator));
            }
            return Exit.CONTINUE;
        }
        return statement.isEmptyStmt() ? Exit.CONTINUE : Exit.UNKNOWN;
    }

    public enum Exit {
        CONTINUE, RETURN, UNKNOWN
    }

    /** Постоянный параметр разрешено задать один раз и использовать во всех строках. */
    public record BoundValue(MethodCallExpr call, ConstantEvaluator evaluator) {
        public boolean changesWith(ConstantEvaluator current) {
            if (call.getNameAsString().equals("setNull")) {
                return false;
            }
            Expression value = call.getArgument(1);
            Optional<Object> before = evaluator.value(value);
            Optional<Object> after = current.value(value);
            return before.isPresent() && after.isPresent() && !before.get().equals(after.get());
        }
    }
}
