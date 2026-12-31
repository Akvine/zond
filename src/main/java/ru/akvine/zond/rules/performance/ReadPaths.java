package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

/** Совместимость двух чтений в одном выполнении метода, лямбды или витка цикла. */
public final class ReadPaths {
    private ReadPaths() {
    }

    // Оба чтения выполняются за один проход метода: не в разных ветках, не в разных лямбдах и циклах
    public static boolean runOneAfterAnother(MethodCallExpr first, MethodCallExpr second) {
        return first.findAncestor(Statement.class).orElse(null) != second.findAncestor(Statement.class).orElse(null)
                && sameExecution(first, second);
    }

    public static boolean compatible(MethodCallExpr first, MethodCallExpr second) {
        return sameExecution(first, second) && ReadConditions.at(first, ReadUse.naming(null))
                .compatible(ReadConditions.at(second, ReadUse.naming(null)));
    }

    public static boolean sameExecution(MethodCallExpr first, MethodCallExpr second) {
        return lambdaOf(first) == lambdaOf(second)
                && Loops.enclosingIteration(first).orElse(null) == Loops.enclosingIteration(second).orElse(null)
                && !isEitherOr(first, second);
    }

    public static LambdaExpr lambdaOf(MethodCallExpr call) {
        return call.findAncestor(LambdaExpr.class).orElse(null);
    }

    public static boolean isEitherOr(MethodCallExpr first, MethodCallExpr second) {
        Node child = first;
        Node current = first.getParentNode().orElse(null);
        while (current != null && !Nodes.isInside(second, current)) {
            // Выход после первого чтения не позволяет попасть во вторую ветку.
            if (current instanceof BlockStmt block && endsWithExit(block)
                    || current instanceof Statement statement && (statement.isReturnStmt() || statement.isThrowStmt())) {
                return true;
            }
            child = current;
            current = current.getParentNode().orElse(null);
        }
        if (current == null) {
            return false;
        }
        Node other = current.getChildNodes().stream()
                .filter(node -> node == second || Nodes.isInside(second, node))
                .findFirst()
                .orElse(null);
        return areAlternatives(current, child, other);
    }

    // Две части одного оператора, из которых выполняется только одна
    public static boolean areAlternatives(Node common, Node branch, Node other) {
        if (common instanceof IfStmt choice) {
            return branch != choice.getCondition() && other != choice.getCondition();
        }
        if (common instanceof ConditionalExpr choice) {
            return branch != choice.getCondition() && other != choice.getCondition();
        }
        // try { repository.findByCode(code) } catch (...) { repository.findByCode(code) } - повторная попытка
        if (common instanceof TryStmt) {
            return branch instanceof CatchClause || other instanceof CatchClause;
        }
        return branch instanceof SwitchEntry && other instanceof SwitchEntry;
    }

    public static boolean endsWithExit(BlockStmt block) {
        return block.getStatements().getLast()
                .filter(last -> last.isReturnStmt() || last.isThrowStmt()
                        || last.isContinueStmt() || last.isBreakStmt())
                .isPresent();
    }
}
