package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.YieldStmt;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.ArrayList;
import java.util.List;

/** Только выражения, передающие результат этому switch. Вложенный switch обрабатывается отдельно. */
public final class SwitchValues {
    private static final int MAX_CASES = 64;

    private SwitchValues() {
    }

    public static List<Expression> results(SwitchExpr choice, ArgumentFacts facts) {
        if (choice.getEntries().size() > MAX_CASES) {
            return List.of();
        }
        List<SwitchEntry> entries = ConstantValues.liveEntries(choice, facts.constant(choice.getSelector()))
                .orElse(choice.getEntries());
        List<Expression> values = new ArrayList<>();
        for (SwitchEntry entry : entries) {
            if (entry.getType() == SwitchEntry.Type.EXPRESSION && entry.getStatements().size() == 1) {
                Statement body = entry.getStatement(0);
                if (body.isExpressionStmt()) {
                    values.add(body.asExpressionStmt().getExpression());
                    continue;
                }
            }
            for (YieldStmt result : entry.findAll(YieldStmt.class)) {
                if (result.findAncestor(SwitchExpr.class).orElse(null) == choice && facts.reachable(result, choice)) {
                    values.add(result.getExpression());
                }
            }
        }
        return values;
    }

    public static boolean returnsText(SwitchExpr choice) {
        List<Expression> results = results(choice, new ArgumentFacts());
        return !results.isEmpty() && results.stream().allMatch(item -> item.isStringLiteralExpr()
                || item.isTextBlockLiteralExpr() || item.isNullLiteralExpr()
                || LocalTypes.typeOf(item).filter("String"::equals).isPresent());
    }
}
