package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ConstantValues;

import java.util.ArrayList;
import java.util.List;

/** Последовательность на однозначно выбранном пути фабрики. Неизвестная развилка запрещает вывод. */
public final class ExceptionFactoryBody {
    private static final int MAX_STEPS = 64;
    private static final int MAX_DEPTH = 10;
    private final ArgumentFacts facts;
    private final List<Expression> operations = new ArrayList<>();
    private Expression result;
    private boolean exited;
    private boolean thrown;

    public ExceptionFactoryBody(ArgumentFacts facts) {
        this.facts = facts;
    }

    public static ExceptionFactoryBody select(MethodDeclaration method, ArgumentFacts facts) {
        ExceptionFactoryBody body = new ExceptionFactoryBody(facts);
        return method.getBody().filter(block -> body.collect(block, 0)).isPresent() ? body : null;
    }

    public List<Expression> operations() {
        return operations;
    }

    public Expression result() {
        return result;
    }

    public boolean thrown() {
        return thrown;
    }

    public boolean collect(Statement statement, int depth) {
        if (depth > MAX_DEPTH || operations.size() >= MAX_STEPS) {
            return false;
        }
        if (statement.isBlockStmt()) {
            for (Statement step : statement.asBlockStmt().getStatements()) {
                if (!collect(step, depth + 1)) {
                    return false;
                }
                if (exited) {
                    break;
                }
            }
            return true;
        }
        if (statement instanceof ReturnStmt returned) {
            result = returned.getExpression().orElse(null);
            exited = true;
            return true;
        }
        if (statement instanceof ThrowStmt exit) {
            result = exit.getExpression();
            exited = true;
            thrown = true;
            return true;
        }
        if (statement instanceof IfStmt branch) {
            Boolean condition = facts.condition(branch.getCondition()).orElse(null);
            if (condition == null) {
                return false;
            }
            Statement chosen = condition ? branch.getThenStmt() : branch.getElseStmt().orElse(null);
            return chosen == null || collect(chosen, depth + 1);
        }
        if (statement instanceof SwitchStmt choice) {
            List<SwitchEntry> selected = ConstantValues.liveEntries(choice, facts.constant(choice.getSelector())).orElse(null);
            if (selected == null) {
                return false;
            }
            for (SwitchEntry entry : selected) {
                for (Statement step : entry.getStatements()) {
                    if (step.isBreakStmt() && step.asBreakStmt().getLabel().isEmpty()) {
                        return true;
                    }
                    if (!collect(step, depth + 1)) {
                        return false;
                    }
                    if (exited) {
                        return true;
                    }
                }
            }
            return true;
        }
        if (statement.isExpressionStmt()) {
            Expression step = statement.asExpressionStmt().getExpression();
            if (!ExceptionCauses.isFactoryStep(step)) {
                return false;
            }
            operations.add(step);
            return true;
        }
        return statement.isEmptyStmt();
    }
}
