package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.RelationalQueries.Kind;
import ru.akvine.zond.rules.support.sql.SelectTables.Column;
import ru.akvine.zond.rules.support.sql.SelectTables.Source;

import java.util.List;
import java.util.OptionalInt;
import java.util.Set;

/** Сопоставляет ширину и возможное число строк подзапроса с тем, как используется его результат. */
public final class SelectSubqueries {
    private static final Set<String> COMPARE = Set.of("=", "<", ">", "<=", ">=", "<>", "!=");
    private static final Set<String> QUANTIFIERS = Set.of("any", "all", "some");
    private static final Set<String> SCALAR_CONTEXT = Set.of("select", ",", "then", "else", "returning", "+", "-", "*", "/");
    private final SelectBlock block;
    private final SelectFunctions functions;
    private final SqlTokens sql;
    private final SelectDocument query;

    public SelectSubqueries(SelectBlock block, SelectFunctions functions) {
        this.block = block;
        this.functions = functions;
        query = block.query();
        sql = block.sql();
    }

    public void inspect() {
        nullList();
        SelectBlock next = query.nextOperand(block);
        if (next != null) {
            compare(next);
        }
        int open = block.start() - 1;
        if (!sql.is(open, "(") || query.pair(open) != block.end()) {
            return;
        }
        int operation = open - 1;
        boolean membership = sql.is(operation, "in");
        boolean quantified = QUANTIFIERS.contains(sql.symbol(operation)) && COMPARE.contains(sql.symbol(operation - 1));
        boolean comparison = COMPARE.contains(sql.symbol(operation));
        if (!membership && !quantified && !comparison && !scalarPosition(operation, open)) {
            return;
        }
        int left = operation - 1;
        if (quantified || membership && sql.is(left, "not")) {
            left--;
        }
        int expected = membership || comparison || quantified ? tupleWidth(left) : 1;
        OptionalInt width = block.width();
        if (width.isEmpty()) {
            return;
        }
        if (expected != width.getAsInt()) {
            if (expected > 0) {
                block.report(Kind.SUBQUERY_WIDTH, "Ожидается полей " + expected
                        + ", а вложенный SELECT возвращает " + width.getAsInt() + ". Сверьте проекции и кортежи.");
            }
            return;
        }
        if (membership && sql.is(operation - 1, "not") && expected == 1) {
            nullableOutput();
        }
        if (!membership && !quantified && mayReturnMany() && !query.unvisitedProjection(block.start())) {
            block.report(Kind.SCALAR, "В скалярном подзапросе к «" + block.tables().sources().get(0).alias()
                    + "» возможны несколько строк. Проверьте уникальность условия, агрегацию или использование IN.");
        }
    }

    private boolean scalarPosition(int previous, int open) {
        if (!SCALAR_CONTEXT.contains(sql.symbol(previous))) {
            return false;
        }
        if (!sql.is(previous, ",") && !sql.is(previous, "*")) {
            return true;
        }
        int depth = sql.depth(open);
        for (int i = previous - 1; i >= 0 && sql.depth(i) >= depth; i--) {
            if (sql.depth(i) == depth) {
                if (sql.is(i, "from") || sql.is(i, "with")) {
                    return false;
                }
                if (sql.is(i, "select") || sql.is(i, "where")) {
                    return true;
                }
            }
        }
        return false;
    }

    private int tupleWidth(int left) {
        if (!sql.is(left, ")")) {
            return 1;
        }
        int open = query.pair(left);
        if (sql.identifier(open - 1) && !sql.is(open - 1, "row") && !sql.is(open - 1, "where")
                && !sql.is(open - 1, "and") && !sql.is(open - 1, "or") && !sql.is(open - 1, "on")
                && !sql.is(open - 1, "having") && !sql.is(open - 1, "select")) {
            return 1;
        }
        QuerySpan value = new QuerySpan(open + 1, left);
        if (value.starts(sql, "select")) {
            return -1;
        }
        return value.items(sql).size();
    }

    private void compare(SelectBlock next) {
        OptionalInt left = block.width();
        OptionalInt right = next.width();
        if (left.isPresent() && right.isPresent() && left.getAsInt() != right.getAsInt()) {
            block.report(Kind.SET_WIDTH, "Слева и справа от операции над наборами разное число полей ("
                    + left.getAsInt() + " и " + right.getAsInt() + "). Сверьте порядок и состав SELECT.");
        }
    }

    private boolean mayReturnMany() {
        List<Source> sources = block.tables().sources();
        if (sources.size() != 1 || sources.get(0).table() == null || block.scalarLimit()
                || !block.part("limit").empty() || !block.part("fetch").empty()
                || !block.part("having").empty() || !block.part("qualify").empty()
                || functions.grouped() && block.part("group").empty()) {
            return false;
        }
        Source source = sources.get(0);
        Set<String> fixed = new SelectPredicates(block).fixedColumns(source);
        if (source.table().isUnique(fixed)) {
            return false;
        }
        QuerySpan where = block.part("where");
        if (!where.empty() && fixed.isEmpty()) {
            return false;
        }
        if (block.distinct() || !block.part("group").empty()) {
            QuerySpan list = block.distinct() ? block.part("select") : block.part("group");
            List<QuerySpan> items = list.items(sql);
            if (items.size() != 1) {
                return false;
            }
            Column column = block.tables().column(items.get(0));
            if (column == null || fixed.contains(column.name())) {
                return false;
            }
        }
        return true;
    }

    private void nullableOutput() {
        QuerySpan expression = block.outputs().get(0).value().withoutCast(query);
        if (expression.size() == 1 && sql.is(expression.start(), "null")) {
            nullIn("NULL");
            return;
        }
        Column column = block.tables().column(expression);
        if (column != null && column.known() && !new SelectPredicates(block).nonNull(column)
                && block.part("having").empty()) {
            nullIn(column.qualified());
        }
    }

    private void nullList() {
        for (int i = block.start(); i < block.end(); i++) {
            int after = query.skipSubquery(i);
            if (after > i) {
                i = after;
                continue;
            }
            if (!sql.is(i, "not") || !sql.is(i + 1, "in") || !sql.is(i + 2, "(")) {
                continue;
            }
            QuerySpan list = new QuerySpan(i + 3, query.pair(i + 2));
            if (!list.starts(sql, "select") && !list.starts(sql, "with")) {
                for (QuerySpan entry : list.items(sql)) {
                    QuerySpan value = entry.withoutCast(query);
                    if (value.size() == 1 && value.starts(sql, "null")) {
                        nullIn("NULL");
                        break;
                    }
                }
            }
        }
    }

    private void nullIn(String expression) {
        block.report(Kind.NOT_IN, "В правой части NOT IN возможно значение NULL (" + expression
                + "). Совпадений нет, а предикат может вернуть UNKNOWN. Проверьте IS NOT NULL или NOT EXISTS.");
    }
}
