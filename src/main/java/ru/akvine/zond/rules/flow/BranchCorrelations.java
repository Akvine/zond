package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Collections;
import java.util.Map;
import java.util.Set;

/** Связывает известное значение переменной с условием, при котором оно получено. */
public final class BranchCorrelations {
    private final FlowAccesses accesses;
    private final Map<String, String> primitiveTypes;

    public BranchCorrelations(FlowAccesses accesses, Map<String, String> primitiveTypes) {
        this.accesses = accesses;
        this.primitiveTypes = primitiveTypes;
    }

    /**
     * Если A && flag ложно, то при flag == true верны факты ветви !A. Симметрично для A || flag.
     * Это работает и при распаковке Boolean. Запись в значение или флаг удаляет связь в FlowState.assign.
     */
    public static FlowState shortCircuit(
            Expression right, boolean conjunction, FlowState skipped, FlowState evaluated) {
        FlowState joined = FlowState.join(skipped, evaluated);
        if (skipped == null || evaluated == null || joined == skipped || joined == evaluated) {
            return joined;
        }
        Expression expression = Nodes.unwrap(right);
        boolean flagValue = conjunction;
        if (expression instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            flagValue = !flagValue;
            expression = Nodes.unwrap(unary.getExpression());
        }
        if (!(expression instanceof NameExpr name)) {
            return joined;
        }
        String flag = name.getNameAsString();
        if (!skipped.has(flag) || !evaluated.has(flag)) {
            return joined;
        }
        for (String variable : skipped.names()) {
            FlowValue value = skipped.get(variable);
            FlowValue other = evaluated.get(variable);
            if (!variable.equals(flag) && !variable.startsWith(FlowAccessPaths.THIS) && value.isNotNull()
                    && !value.numeric() && other != null && other.isNullish()) {
                joined.correlate(new FlowState.Correlation(variable, flag, flagValue, value, Set.of(flag)));
            }
        }
        return joined;
    }

    /**
     * Сохраняет различие ветвей по null для последующих проверок того же условия.
     * Добавление корреляции не меняет набор переменных состояния.
     */
    public void correlate(IfStmt statement, FlowState thenEnd, FlowState elseEnd, FlowState joined) {
        Set<String> assigned = null;
        Set<String> dependencies = null;
        String stableCondition = null;
        for (String name : joined.names()) {
            FlowValue thenValue = thenEnd.get(name);
            FlowValue elseValue = elseEnd.get(name);
            if (thenValue == null || elseValue == null || thenValue.isNullish() == elseValue.isNullish()) {
                continue;
            }

            // Дерево и текст условия нужны только при наличии хотя бы одной такой переменной.
            if (assigned == null) {
                assigned = accesses.assignedIn(statement);
                dependencies = FlowAccesses.namesIn(statement.getCondition());
                if (Collections.disjoint(dependencies, assigned)) {
                    stableCondition = statement.getCondition().toString();
                }
            }

            boolean setInThen = !thenValue.isNullish();
            FlowValue value = setInThen ? thenValue : elseValue;
            if (stableCondition != null) {
                joined.correlate(new FlowState.Correlation(name, stableCondition, setInThen, value, dependencies));
            }
            FlowState initialized = setInThen ? thenEnd : elseEnd;
            FlowState uninitialized = setInThen ? elseEnd : thenEnd;
            for (String flag : assigned) {
                if (!flag.equals(name)) {
                    correlateFlag(name, value, flag, initialized.get(flag), uninitialized.get(flag), joined);
                }
            }
        }
    }

    /** Флаг мог получить как константу, так и значение сравнения в ветви с присваиванием. */
    public void correlateFlag(String name, FlowValue value, String flag, FlowValue initialized,
                              FlowValue uninitialized, FlowState joined) {
        if (initialized == null || uninitialized == null) {
            return;
        }

        boolean oppositeConstants = initialized.isConstant() && uninitialized.isConstant()
                && initialized.min() != uninitialized.min() && initialized.min() + uninitialized.min() == 1;
        if (oppositeConstants) {
            joined.correlate(new FlowState.Correlation(name, flag, initialized.min() == 1, value, Set.of(flag)));
            return;
        }

        boolean computedFlag = "boolean".equals(primitiveTypes.get(flag))
                && (uninitialized.isConstant(0) || uninitialized.isConstant(1))
                && !initialized.isConstant(uninitialized.min());
        if (computedFlag) {
            joined.correlate(new FlowState.Correlation(name, flag, uninitialized.isConstant(0), value, Set.of(flag)));
        }
    }

    /**
     * Если объект создаётся в начале try под условием, то повторное условие в catch
     * или finally связываем с присваиванием, пока имя и само условие не менялись.
     */
    public void correlateGuardedStart(TryStmt statement, FlowState handler) {
        BlockStmt block = statement.getTryBlock();
        if (block.getStatements().isEmpty() || !(block.getStatement(0) instanceof IfStmt guard)
                || guard.getElseStmt().isPresent()) {
            return;
        }
        Statement start = guard.getThenStmt() instanceof BlockStmt then
                ? then.getStatements().getFirst().orElse(null)
                : guard.getThenStmt();
        if (!(start instanceof ExpressionStmt expression)
                || !(expression.getExpression() instanceof AssignExpr assignment)
                || assignment.getOperator() != AssignExpr.Operator.ASSIGN
                || !(assignment.getTarget() instanceof NameExpr target)
                || !(Nodes.unwrap(assignment.getValue()) instanceof ObjectCreationExpr)) {
            return;
        }

        String name = target.getNameAsString();
        if (!handler.has(name) || block.findFirst(AssignExpr.class, other -> other != assignment
                && other.getTarget() instanceof NameExpr variable && variable.getNameAsString().equals(name)).isPresent()) {
            return;
        }
        Expression condition = Nodes.unwrap(guard.getCondition());
        Set<String> dependencies = FlowAccesses.namesIn(condition);
        if (Collections.disjoint(dependencies, accesses.assignedIn(block))) {
            FlowValue value = FlowValue.notNull("значение создано в начале try под тем же условием", assignment);
            handler.correlate(new FlowState.Correlation(name, condition.toString(), true, value, dependencies));
        }
    }
}
