package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.WhileStmt;

/** Область связывания переменной образца Java 21 определяется успешностью сопоставления. */
public final class PatternScopes {
    private PatternScopes() {
    }

    public static boolean visible(TypePatternExpr variable, Node usage) {
        for (Node owner = variable.getParentNode().orElse(null); owner != null; owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof SwitchEntry entry) {
                return entry.getLabels().stream().anyMatch(label -> label == variable || Nodes.isInside(variable, label))
                        && Nodes.isInside(usage, entry);
            }
            if (owner instanceof InstanceOfExpr test) {
                return bound(test, usage);
            }
        }
        return false;
    }

    // Движемся от instanceof наружу. Перенос логического результата в локальную
    // переменную не переносит область видимости образца и не требует разрешения других имён.
    private static boolean bound(InstanceOfExpr test, Node usage) {
        boolean onTrue = true;
        Node child = test;
        for (Node parent = child.getParentNode().orElse(null); parent != null;
             child = parent, parent = child.getParentNode().orElse(null)) {
            if (parent instanceof EnclosedExpr) {
                continue;
            }
            if (parent instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
                onTrue = !onTrue;
                continue;
            }
            if (parent instanceof BinaryExpr binary
                    && binary.getOperator() == (onTrue ? BinaryExpr.Operator.AND : BinaryExpr.Operator.OR)) {
                if (child == binary.getLeft() && contains(binary.getRight(), usage)) {
                    return true;
                }
                continue;
            }
            if (parent instanceof ConditionalExpr choice && child == choice.getCondition()) {
                return contains(onTrue ? choice.getThenExpr() : choice.getElseExpr(), usage);
            }
            if (parent instanceof IfStmt branch && child == branch.getCondition()) {
                Statement alternative = branch.getElseStmt().orElse(null);
                Statement selected = onTrue ? branch.getThenStmt() : alternative;
                Statement other = onTrue ? alternative : branch.getThenStmt();
                return selected != null && contains(selected, usage)
                        || other != null && exits(other) && follows(branch, usage);
            }
            if (parent instanceof WhileStmt loop && child == loop.getCondition()) {
                return onTrue ? contains(loop.getBody(), usage) : afterLoop(loop, usage);
            }
            if (parent instanceof ForStmt loop && child == loop.getCompare().orElse(null)) {
                return onTrue ? contains(loop.getBody(), usage)
                        || loop.getUpdate().stream().anyMatch(update -> contains(update, usage)) : afterLoop(loop, usage);
            }
            return !onTrue && parent instanceof DoStmt loop && child == loop.getCondition() && afterLoop(loop, usage);
        }
        return false;
    }

    private static boolean contains(Node tree, Node usage) {
        return tree == usage || Nodes.isInside(usage, tree);
    }

    private static boolean afterLoop(Statement loop, Node usage) {
        return follows(loop, usage) && loop.findFirst(BreakStmt.class).isEmpty();
    }

    private static boolean follows(Statement statement, Node usage) {
        Node parent = statement.getParentNode().orElse(null);
        return (parent instanceof BlockStmt || parent instanceof SwitchEntry) && contains(parent, usage)
                && statement.getEnd().isPresent() && usage.getBegin().isPresent()
                && statement.getEnd().get().isBefore(usage.getBegin().get());
    }

    private static boolean exits(Statement statement) {
        if (statement instanceof BlockStmt block) {
            return !block.getStatements().isEmpty() && exits(block.getStatements().getLast().orElseThrow());
        }
        if (statement instanceof IfStmt nested) {
            return exits(nested.getThenStmt()) && nested.getElseStmt().filter(PatternScopes::exits).isPresent();
        }
        return statement.isReturnStmt() || statement.isThrowStmt() || statement.isBreakStmt()
                || statement.isContinueStmt() || statement.isYieldStmt();
    }
}
