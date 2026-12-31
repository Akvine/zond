package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.RelationalQueries.Kind;
import ru.akvine.zond.rules.support.sql.SelectFunctions.Call;
import ru.akvine.zond.rules.support.sql.SelectTables.Column;
import ru.akvine.zond.rules.support.sql.SelectTables.Join;
import ru.akvine.zond.rules.support.sql.SelectTables.Source;

import java.util.List;
import java.util.Set;

/** Проверки кардинальности и строк без совпадений при соединении таблиц. */
public final class SelectJoins {
    private final SelectBlock block;
    private final SqlTokens sql;
    private final SelectPredicates filters;
    private final List<Source> tables;

    private SelectJoins(SelectBlock block) {
        this.block = block;
        sql = block.sql();
        filters = new SelectPredicates(block);
        tables = block.tables().sources();
    }

    public static void inspect(SelectBlock block, SelectFunctions functions) {
        if (block.tables().sources().size() < 2) {
            return;
        }
        SelectJoins joins = new SelectJoins(block);
        joins.rejectedRows();
        if (functions.grouped() && joins.tables.size() == 2) {
            joins.totals(functions.calls());
        }
    }

    public static void inspectFilters(SelectBlock block) {
        if (block.tables().sources().size() >= 2) {
            new SelectJoins(block).rejectedRows();
        }
    }

    public void rejectedRows() {
        for (int i = 0; i < tables.size(); i++) {
            Source table = tables.get(i);
            if (!block.tables().nullable(table) || table.join() == Join.FULL
                    || table.join() != Join.LEFT && !(i == 0 && tables.get(1).join() == Join.RIGHT)) {
                continue;
            }
            if (filters.rejects(block.part("where"), table, false)) {
                rejection(table, "WHERE");
                continue;
            }
            for (int next = i + 1; next < tables.size(); next++) {
                Source joined = tables.get(next);
                if (joined.join() == Join.INNER && !joined.using()
                        && filters.rejects(joined.condition(), table, false)) {
                    rejection(table, "INNER JOIN с " + joined.alias());
                    break;
                }
            }
        }
    }

    private void rejection(Source table, String place) {
        block.report(Kind.OUTER_FILTER, place + " отбрасывает строки без соответствия в «" + table.alias()
                + "». Чтобы сохранить их, проверьте перенос условия в ON или тип следующего JOIN."
                + " Если нужны только совпадения, проверьте INNER JOIN и сравните планы выполнения.");
    }

    private void totals(List<Call> calls) {
        Source first = tables.get(0);
        Source second = tables.get(1);
        Source base = second.join() == Join.RIGHT ? second : first;
        Source detail = base == first ? second : first;
        if (second.join() == Join.CROSS || second.join() == Join.FULL || !groupedOnlyBy(base)) {
            return;
        }
        boolean outer = block.tables().nullable(detail);
        for (Call call : calls) {
            if (call.window() || call.filtered() || !block.part("select").contains(call.at())) {
                continue;
            }
            QuerySpan argument = call.argument().unwrap(block.query());
            Column column = block.tables().column(argument);
            if (outer && call.name().equals("count") && !block.part("group").empty()
                    && block.part("having").empty() && unconditional(argument, column, base)
                    && !mentions(block.part("where"), detail)) {
                block.report(Kind.COUNT_OUTER, "Группа по «" + base.alias() + "» содержит строку даже при отсутствии «"
                        + detail.alias() + "». Для числа совпадений учитывайте обязательный ключ связанной таблицы.");
            }
            if (call.name().equals("sum") && column != null && column.source() == base && column.known()
                    && !mentions(block.part("where"), detail) && repeated(second, base, detail)) {
                block.report(Kind.JOIN_SUM, "На одну строку «" + base.alias() + "» возможны несколько строк «"
                        + detail.alias() + "». SUM(" + column.qualified()
                        + ") сложит значение несколько раз. Проверьте группировку до JOIN.");
            }
        }
    }

    private boolean groupedOnlyBy(Source base) {
        for (QuerySpan item : block.part("group").items(sql)) {
            Column group = block.tables().column(block.resolveOutput(item, true));
            if (group == null || group.source() != base) {
                return false;
            }
        }
        return true;
    }

    private boolean unconditional(QuerySpan argument, Column column, Source base) {
        return argument.size() == 1 && (sql.is(argument.start(), "*")
                || sql.symbol(argument.start()).matches("[0-9]+"))
                || column != null && column.source() == base && column.mandatory();
    }

    private boolean repeated(Source join, Source base, Source detail) {
        if (detail.table() == null || base.table() == null || join.using()) {
            return false;
        }
        QuerySpan expression = join.condition().unwrap(block.query());
        int equals = expression.find(sql, "=");
        if (equals < 0) {
            return false;
        }
        Column left = block.tables().column(new QuerySpan(expression.start(), equals));
        Column right = block.tables().column(new QuerySpan(equals + 1, expression.end()));
        if (left == null || right == null || !left.known() || !right.known() || left.source() == right.source()) {
            return false;
        }
        Column parent = left.source() == base ? left : right;
        Column child = left.source() == base ? right : left;
        return base.table().isUnique(Set.of(parent.name())) && detail.table().isForeignKey(child.name())
                && !detail.table().isUnique(Set.of(child.name()));
    }

    private boolean mentions(QuerySpan condition, Source source) {
        for (int i = condition.start(); i < condition.end(); i++) {
            if (sql.name(i).equals(source.alias()) && sql.is(i + 1, ".")
                    || sql.identifier(i) && !sql.is(i - 1, ".") && source.declared(sql.name(i))) {
                return true;
            }
        }
        return false;
    }
}
