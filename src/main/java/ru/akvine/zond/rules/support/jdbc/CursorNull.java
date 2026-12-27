package ru.akvine.zond.rules.support.jdbc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.ResultSetReaders;
import ru.akvine.zond.rules.support.SqlProjection;

import java.util.ArrayList;
import java.util.List;

/** wasNull относится к последнему чтению колонки того же курсора, независимо от имени переменной. */
public final class CursorNull {
    private CursorNull() {
    }

    public static void check(MethodCallExpr cursor, MethodCallExpr indicator, List<MethodCallExpr> prior,
                             boolean escaped, List<JdbcCursors.Finding> findings) {
        if (escaped) {
            return;
        }
        List<MethodCallExpr> reads = new ArrayList<>();
        for (MethodCallExpr call : prior) {
            if (!Evidence.before(call, indicator)) {
                continue;
            }
            boolean column = ResultSetReaders.getter(call) && !call.getNameAsString().equals("findColumn");
            if ((column || CursorPosition.moves(call)) && Branches.isConditionalBefore(call, indicator)) {
                return;
            }
            if (CursorPosition.moves(call)) {
                reads.clear();
            } else if (column) {
                reads.add(call);
            }
        }
        if (reads.isEmpty()) {
            findings.add(new JdbcCursors.Finding(JdbcCursors.Kind.NULL_INDICATOR, cursor, cursor, indicator,
                    "Перед wasNull() на этой строке не прочитана колонка. Сначала получите значение через get...()."));
        } else if (reads.size() > 1) {
            compareLast(cursor, indicator, reads, findings);
        }
    }

    private static void compareLast(MethodCallExpr cursor, MethodCallExpr indicator, List<MethodCallExpr> reads,
                                    List<JdbcCursors.Finding> findings) {
        Statement statement = indicator.findAncestor(Statement.class).orElse(null);
        if (statement == null) {
            return;
        }
        MethodCallExpr last = reads.getLast();
        List<Node> decisions = decisions(statement);
        if (used(last, decisions)) {
            return;
        }
        for (int i = reads.size() - 2; i >= 0; i--) {
            MethodCallExpr value = reads.get(i);
            if (!used(value, decisions)) {
                continue;
            }
            Object expected = ConstantValues.evaluate(value.getArgument(0)).orElse(null);
            Object actual = ConstantValues.evaluate(last.getArgument(0)).orElse(null);
            if (different(cursor, expected, actual)) {
                findings.add(new JdbcCursors.Finding(JdbcCursors.Kind.NULL_INDICATOR, cursor, last, indicator,
                        "wasNull() проверит колонку " + actual + ", хотя в ветвлении используется значение колонки "
                                + expected + ". Сохраните признак NULL сразу после чтения нужной колонки."));
            }
            return;
        }
    }

    private static boolean different(MethodCallExpr cursor, Object expected, Object actual) {
        if (expected instanceof Number first && actual instanceof Number second) {
            return first.longValue() != second.longValue();
        }
        if (expected instanceof String first && actual instanceof String second) {
            return !first.equalsIgnoreCase(second);
        }
        Object label = expected instanceof String ? expected : actual;
        Object position = expected instanceof Number ? expected : actual;
        if (!(label instanceof String name) || !(position instanceof Number index)) {
            return false;
        }
        List<String> queries = ResultSetReaders.queryForCursor(cursor).map(QueryVariants::resolve).orElse(List.of());
        if (queries.isEmpty()) {
            return false;
        }
        DbSchema empty = DbSchema.of(List.of());
        for (String query : queries) {
            SqlProjection shape = SqlProjection.select(query, empty).orElse(null);
            if (shape == null || !shape.completeLabels() || index.longValue() <= 0
                    || index.longValue() > shape.columns().size() || shape.find(name).isEmpty()
                    || shape.columns().get(index.intValue() - 1).label().equalsIgnoreCase(name)) {
                return false;
            }
        }
        return true;
    }

    private static List<Node> decisions(Statement statement) {
        if (statement instanceof IfStmt branch && branch.getElseStmt().isEmpty()
                && branch.getParentNode().orElse(null) instanceof BlockStmt block) {
            for (int i = 0; i + 1 < block.getStatements().size(); i++) {
                if (block.getStatement(i) == branch && block.getStatement(i + 1).isReturnStmt()) {
                    return List.of(statement, block.getStatement(i + 1));
                }
            }
        }
        return List.of(statement);
    }

    private static boolean used(MethodCallExpr read, List<Node> decisions) {
        Node variable = Evidence.assigned(read).map(Node.class::cast).orElse(null);
        if (variable == null && read.getParentNode().orElse(null) instanceof AssignExpr assignment) {
            variable = LocalTypes.findDeclaration(assignment.getTarget()).orElse(null);
        }
        if (variable == null || ConstantValues.isReassigned(variable)) {
            return false;
        }
        Node declared = variable;
        return decisions.stream().anyMatch(statement -> statement.findFirst(NameExpr.class,
                name -> LocalTypes.findDeclaration(name).orElse(null) == declared).isPresent());
    }
}
