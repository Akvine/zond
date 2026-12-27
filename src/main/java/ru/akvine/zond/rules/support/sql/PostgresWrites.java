package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.RelationalQueries.Kind;

import java.util.Set;
import java.util.function.BiConsumer;

/** PostgreSQL DML. Разбор ограничен одним оператором с однозначным именем изменяемой таблицы. */
public final class PostgresWrites {
    private static final Set<String> END_SET = Set.of("from", "where", "returning");
    private static final Set<String> NO_ALIAS = Set.of("set", "where", "returning", "values", "select",
            "default", "overriding", "on", "join", "left", "right", "inner", "full", "cross");

    public record Target(String name, String alias, int after, DbSchema.Table table) {
    }

    private final SqlTokens sql;
    private final DbSchema schema;
    private final BiConsumer<Kind, String> findings;

    private PostgresWrites(SqlTokens sql, DbSchema schema, BiConsumer<Kind, String> findings) {
        this.sql = sql;
        this.schema = schema;
        this.findings = findings;
    }

    public static void inspect(SqlTokens sql, String text, DbSchema schema, BiConsumer<Kind, String> findings) {
        int command = sql.command();
        boolean insert = sql.is(command, "insert") && sql.is(command + 1, "into");
        if (!insert && !sql.is(command, "update")) {
            return;
        }
        PostgresWrites writes = new PostgresWrites(sql, schema, findings);
        Target destination = writes.target(command + (insert ? 2 : 1));
        if (destination == null) {
            return;
        }
        if (insert) {
            int conflict = sql.find(destination.after(), 0, "conflict");
            if (conflict > 0 && sql.is(conflict - 1, "on")) {
                PostgresUpserts.inspect(sql, text, destination, conflict, findings);
                int operation = sql.find(conflict + 1, 0, "do");
                if (operation >= 0 && sql.is(operation + 1, "update")) {
                    writes.assignments(destination, operation + 2, false);
                }
            }
        } else {
            writes.assignments(destination, destination.after(), true);
        }
    }

    private Target target(int index) {
        if (sql.is(index, "only")) {
            index++;
        }
        if (!sql.identifier(index)) {
            return null;
        }
        int last = sql.qualifiedNameEnd(index);
        if (sql.tokens().get(last).quoted()) {
            return null;
        }
        String name = sql.name(last);
        int next = last + 1;
        if (sql.is(next, "as")) {
            next++;
        }
        String alias = name;
        if (sql.identifier(next) && !NO_ALIAS.contains(sql.symbol(next))) {
            alias = sql.name(next++);
        }
        DbSchema.Table table = schema.findDeclaredTable(name).filter(t -> !t.isOpaque()).orElse(null);
        return new Target(name, alias, next, table);
    }

    private void assignments(Target target, int set, boolean update) {
        if (!sql.is(set, "set")) {
            return;
        }
        int end = set + 1;
        while (end < sql.size() && !(sql.depth(end) == 0 && END_SET.contains(sql.symbol(end)))) {
            end++;
        }
        QuerySpan assignments = new QuerySpan(set + 1, end);
        for (QuerySpan item : assignments.items(sql)) {
            int start = item.start();
            if (item.size() >= 5 && sql.name(start).equals(target.alias())
                    && sql.is(start + 1, ".") && sql.identifier(start + 2) && sql.is(start + 3, "=")
                    && (target.table() == null || target.table().findDeclaredColumn(target.alias()).isEmpty())) {
                findings.accept(Kind.SET_TARGET, "Укажите только «" + sql.name(start + 2)
                        + "» слева от =. Псевдоним таблицы допустим справа от присваивания.");
            }
        }
        if (update && sql.is(end, "from") && target.table() != null) {
            updateFrom(target, assignments, end + 1);
        }
    }

    private void updateFrom(Target target, QuerySpan assignments, int from) {
        Target source = target(from);
        if (source == null || source.table() == null || !sql.is(source.after(), "where")
                || !reads(assignments, source.alias())) {
            return;
        }
        int start = source.after() + 1;
        int returning = sql.find(start, 0, "returning");
        int end = returning < 0 ? sql.size() : returning;
        if (sql.is(end - 1, ";")) {
            end--;
        }
        while (sql.is(start, "(") && sql.close(start) == end - 1) {
            start++;
            end--;
        }
        if (end != start + 7 || !sql.is(start + 1, ".") || !sql.is(start + 3, "=") || !sql.is(start + 5, ".")) {
            return;
        }
        int left = sql.name(start).equals(target.alias()) ? start : start + 4;
        int right = left == start ? start + 4 : start;
        if (!sql.name(left).equals(target.alias()) || !sql.name(right).equals(source.alias())) {
            return;
        }
        String sourceKey = sql.name(right + 2);
        String targetKey = sql.name(left + 2);
        if (target.table().isUnique(Set.of(targetKey)) && source.table().isForeignKey(sourceKey)
                && !source.table().isUnique(Set.of(sourceKey))) {
            findings.accept(Kind.UPDATE_FROM, "Несколько строк «" + source.name() + "» могут подходить одной строке «"
                    + target.name() + "» по " + sourceKey
                    + ". Выбор значения для SET не определён. Задайте единственную строку источника для каждого ключа.");
        }
    }

    private boolean reads(QuerySpan assignments, String alias) {
        for (QuerySpan item : assignments.items(sql)) {
            int equals = item.find(sql, "=");
            if (equals < 0) {
                continue;
            }
            for (int i = equals + 1; i + 2 < item.end(); i++) {
                if (sql.name(i).equals(alias) && sql.is(i + 1, ".") && sql.identifier(i + 2)) {
                    return true;
                }
            }
        }
        return false;
    }
}
