package ru.akvine.zond.rules.support.cql;

import ru.akvine.zond.rules.support.cql.CqlChecks.Kind;
import ru.akvine.zond.rules.support.cql.CqlChecks.Sink;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Действия над строкой, партицией и статическими колонками Cassandra имеют разные требования к ключам. */
public final class CqlWrite {
    private final CqlTable table;
    private final Sink sink;

    private CqlWrite(CqlTable table, Sink sink) {
        this.table = table;
        this.sink = sink;
    }

    public static void check(CqlTokens query, int afterTable, CqlTable table, Sink sink) {
        boolean counter = table != null && table.counters();
        boolean insert = query.is(0, "insert");
        boolean update = query.is(0, "update");
        options(query, counter, sink);
        if (insert) {
            if (counter) {
                sink.report(Kind.COUNTER_WRITE, "Для таблицы со счётчиками используйте UPDATE вместо INSERT.");
            } else {
                new CqlWrite(table, sink).insert(query, afterTable);
            }
            return;
        }
        int where = query.find(afterTable, "where");
        if (where < 0) {
            sink.report(Kind.WRITE_KEY, "UPDATE и DELETE в CQL требуют WHERE с ключом партиции.");
            return;
        }
        if (table != null) {
            CqlWrite writer = new CqlWrite(table, sink);
            int start = update ? query.find(afterTable, "set") : 0;
            int end = update ? where : query.find(1, "from");
            if (start >= 0) {
                writer.change(query, query.range(start + 1, end), update);
            }
        }
    }

    private static void options(CqlTokens query, boolean counter, Sink sink) {
        int using = query.find(1, "using");
        boolean conditional = query.find(1, "if") >= 0;
        if (conditional && counter) {
            sink.report(Kind.COUNTER_WRITE, "Для таблицы со счётчиками нельзя выполнять условное обновление IF.");
        }
        if (using < 0) {
            return;
        }
        int end = query.until(using + 1, Set.of("set", "where", "if"));
        CqlTokens options = query.range(using + 1, end);
        int ttl = options.find(0, "ttl");
        if (ttl >= 0) {
            CqlLimits.ttl(options.after(ttl), counter, false, sink);
        }
        if (options.find(0, "timestamp") >= 0) {
            if (conditional) {
                sink.report(Kind.CONDITIONAL_TIME, "Условная запись IF несовместима с явным USING TIMESTAMP.");
            } else if (counter) {
                sink.report(Kind.COUNTER_OPTIONS, "Для счётчика нельзя задавать USING TIMESTAMP.");
            }
        }
    }

    private void insert(CqlTokens query, int open) {
        int values = query.find(open, "values");
        if (!query.is(open, "(") || values < 0 || !query.is(values + 1, "(")) {
            return;
        }
        List<CqlTokens> names = query.range(open + 1, query.close(open)).split(",");
        List<CqlTokens> data = query.range(values + 2, query.close(values + 1)).split(",");
        if (names.size() != data.size()) {
            sink.report(Kind.WIDTH, "Число значений в VALUES не совпадает с числом колонок INSERT CQL.");
            return;
        }
        Set<String> assigned = new HashSet<>();
        boolean onlyStatic = true;
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i).name(0);
            if (name.isEmpty() || !single(assigned, name)) {
                return;
            }
            if (table != null) {
                if (!column(name) || !CqlValues.check(data.get(i), table.type(name), sink)) {
                    return;
                }
                onlyStatic &= table.partition().contains(name) || table.staticColumn(name);
            }
        }
        if (table == null) {
            return;
        }
        boolean staticInsert = onlyStatic && assigned.stream().anyMatch(table::staticColumn);
        if (!assigned.containsAll(table.partition()) || !staticInsert && !assigned.containsAll(table.clustering())) {
            missingKey();
        }
    }

    private void change(CqlTokens query, CqlTokens fields, boolean update) {
        Set<String> assigned = new HashSet<>();
        boolean staticOnly = fields.size() > 0;
        for (CqlTokens field : fields.split(",")) {
            String name = field.name(0);
            if (name.isEmpty() || !column(name)) {
                return;
            }
            if (table.primary(name)) {
                sink.report(Kind.KEY_WRITE, "Отдельную часть PRIMARY KEY нельзя изменять через SET или удалять как поле.");
                return;
            }
            if (update) {
                if (field.is(1, "=") && !table.type(name).collection() && !table.type(name).counter()
                        && !single(assigned, name)) {
                    return;
                }
                if (!CqlAssignment.valid(field, table.type(name), sink)) {
                    return;
                }
            }
            staticOnly &= table.staticColumn(name);
        }
        CqlPredicates where = CqlPredicates.read(query, table, sink);
        if (!where.usable()) {
            return;
        }
        if (staticOnly && table.clustering().stream().anyMatch(where::has)) {
            sink.report(Kind.STATIC_WRITE, "При изменении только STATIC укажите ключ партиции без кластеризующих колонок.");
        } else if (where.regular(table) || !update && !where.followsClustering(table)
                || table.partition().stream().anyMatch(key -> where.has(key) && !where.point(key))
                || update && table.clustering().stream().anyMatch(key -> where.has(key) && !where.point(key))) {
            sink.report(Kind.WRITE_RESTRICTION, "Проверьте WHERE записи CQL. Допустимы условия по ключу "
                    + "без пропуска промежуточных колонок, диапазоны доступны для удаления.");
        } else if (!where.partitions(table)
                || update && !staticOnly && !table.clustering().stream().allMatch(where::point)) {
            missingKey();
        }
    }

    private boolean single(Set<String> names, String name) {
        if (!names.add(name)) {
            sink.report(Kind.DUPLICATE_WRITE, "В записи Cassandra одна колонка получает несколько значений.");
            return false;
        }
        return true;
    }

    private boolean column(String name) {
        if (!table.columns().containsKey(name)) {
            sink.report(Kind.COLUMN, "Запись CQL обращается к колонке, которой нет в известном определении таблицы.");
            return false;
        }
        return true;
    }

    private void missingKey() {
        sink.report(Kind.WRITE_KEY, "В запросе записи отсутствуют обязательные части ключа партиции или строки Cassandra.");
    }
}
