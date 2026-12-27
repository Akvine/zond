package ru.akvine.zond.rules.support.jdbc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Выявляет только доказанное отсутствие текущей строки. Неизвестный результат next() может быть истинным. */
public final class CursorPosition {
    private static final Set<String> MOVES = Set.of("next", "previous", "afterLast", "beforeFirst",
            "first", "last", "absolute", "relative", "moveToCurrentRow", "moveToInsertRow");

    private CursorPosition() {
    }

    public static boolean moves(MethodCallExpr event) {
        return MOVES.contains(event.getNameAsString());
    }

    public static boolean closesCurrent(MethodCallExpr event) {
        if (event.getArguments().isEmpty()) {
            return true;
        }
        Expression flag = event.getArgument(0);
        return LibrarySymbols.constantOwner(flag, "java.sql.Statement")
                && Set.of("CLOSE_CURRENT_RESULT", "CLOSE_ALL_RESULTS").contains(LibrarySymbols.constantName(flag));
    }

    public static void check(MethodCallExpr cursor, MethodCallExpr read, List<MethodCallExpr> prior,
                             boolean escaped, List<JdbcCursors.Finding> findings) {
        if (escaped) {
            return;
        }
        MethodCallExpr movement = null;
        for (MethodCallExpr event : prior) {
            if (moves(event) && Evidence.before(event, read)) {
                movement = event;
            }
        }
        if (movement != null && !invalid(movement, read, prior)) {
            return;
        }
        String advice = movement == null ? "Курсор ResultSet ещё находится перед первой строкой."
                : "После " + movement.getNameAsString() + "() на этом пути у ResultSet нет текущей строки.";
        findings.add(new JdbcCursors.Finding(JdbcCursors.Kind.POSITION, cursor,
                movement == null ? cursor : movement, read, advice + " Проверьте успешный переход к строке перед чтением."));
    }

    private static boolean invalid(MethodCallExpr movement, MethodCallExpr read, List<MethodCallExpr> prior) {
        if (Guards.guardedByBranch(read, (test, truth) -> !truth && test == movement) || exhausted(movement, read)) {
            return true;
        }
        if (Branches.isConditionalBefore(movement, read)) {
            return false;
        }
        return switch (movement.getNameAsString()) {
            case "beforeFirst", "afterLast" -> true;
            case "absolute" -> movement.getArguments().size() == 1
                    && ConstantValues.evaluate(movement.getArgument(0)).filter(Number.class::isInstance)
                            .map(Number.class::cast).filter(value -> value.longValue() == 0).isPresent();
            case "previous" -> prior.stream().noneMatch(call -> moves(call) && Evidence.before(call, movement));
            default -> false;
        };
    }

    private static boolean exhausted(MethodCallExpr movement, MethodCallExpr read) {
        Node loop = Nodes.enclosingLoop(movement).orElse(null);
        Expression condition = null;
        if (loop instanceof WhileStmt statement) {
            condition = statement.getCondition();
        } else if (loop instanceof ForStmt statement) {
            condition = statement.getCompare().orElse(null);
        }
        return condition != null && Nodes.unwrap(condition) == movement && Evidence.before(loop, read)
                && loop.findFirst(BreakStmt.class).isEmpty();
    }
}
