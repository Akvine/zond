package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.nodeTypes.SwitchNode;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;

import java.util.IdentityHashMap;
import java.util.IntSummaryStatistics;
import java.util.Map;
import java.util.regex.Pattern;

/** Один обход ветвей на switch. Различаем номера вариантов и таблицу перевода символов в коды. */
public final class SwitchNumbers {
    private static final Pattern SMALL_NUMBER = Pattern.compile("\\d{1,4}");
    private static final int MIN_VARIANTS = 3;
    private static final int MIN_CHARACTER_CODES = 4;
    private final Map<SwitchNode, Kind> cases = new IdentityHashMap<>();

    public enum Kind {
        ORDINALS, CHARACTER_CODES, OTHER
    }

    public boolean isPosition(Node number) {
        Node parent = number.getParentNode().orElse(null);
        if (parent instanceof SwitchEntry entry && entry.getParentNode().orElse(null) instanceof SwitchNode owner) {
            return cases.computeIfAbsent(owner, this::classify) == Kind.ORDINALS;
        }
        if (!(parent instanceof ReturnStmt || parent instanceof ExpressionStmt)
                || !(parent.getParentNode().orElse(null) instanceof SwitchEntry entry)
                || entry.getLabels().isEmpty() || !(entry.getParentNode().orElse(null) instanceof SwitchNode owner)) {
            return false;
        }
        return cases.computeIfAbsent(owner, this::classify) == Kind.CHARACTER_CODES;
    }

    private Kind classify(SwitchNode owner) {
        IntSummaryStatistics range = new IntSummaryStatistics();
        int characters = 0;
        int previous = 0;
        for (SwitchEntry branch : owner.getEntries()) {
            if (branch.getLabels().isEmpty()) {
                continue;
            }
            if (branch.getLabels().size() == 1 && branch.getLabels().get(0).isCharLiteralExpr()) {
                int code = codeOf(branch);
                if (code < 0 || range.getCount() > 0 || characters > 0 && code != previous + 1) {
                    return Kind.OTHER;
                }
                previous = code;
                characters++;
                continue;
            }
            for (Expression label : branch.getLabels()) {
                int value = decimal(label);
                if (characters > 0 || value < 0) {
                    return Kind.OTHER;
                }
                range.accept(value);
            }
        }
        if (characters >= MIN_CHARACTER_CODES) {
            return Kind.CHARACTER_CODES;
        }
        if (range.getCount() >= MIN_VARIANTS && range.getMin() <= 1
                && range.getMax() - range.getMin() == range.getCount() - 1) {
            return Kind.ORDINALS;
        }
        return Kind.OTHER;
    }

    private int codeOf(SwitchEntry entry) {
        if (entry.getStatements().size() != 1) {
            return -1;
        }
        Statement only = entry.getStatements().get(0);
        if (only instanceof ReturnStmt result) {
            return decimal(result.getExpression().orElse(null));
        }
        if (only instanceof ExpressionStmt expression && entry.getType() == SwitchEntry.Type.EXPRESSION) {
            return decimal(expression.getExpression());
        }
        return -1;
    }

    private int decimal(Expression expression) {
        if (expression instanceof IntegerLiteralExpr literal && SMALL_NUMBER.matcher(literal.getValue()).matches()) {
            return Integer.parseInt(literal.getValue());
        }
        return -1;
    }
}
