package ru.akvine.zond.rules.support.cql;

import ru.akvine.zond.rules.support.cql.CqlChecks.Kind;
import ru.akvine.zond.rules.support.cql.CqlChecks.Sink;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Выборка Cassandra допускает пропуск предыдущей колонки сортировки только при фиксации равенством. */
public final class CqlSelect {
    private static final Set<String> STOPS = Set.of("order", "per", "limit", "allow", "bypass");
    private final CqlTable table;
    private final CqlPredicates where;
    private final Sink sink;

    private CqlSelect(CqlTable table, CqlPredicates where, Sink sink) {
        this.table = table;
        this.where = where;
        this.sink = sink;
    }

    public static void check(CqlTokens query, int from, CqlTable table, Sink sink) {
        CqlPredicates where = CqlPredicates.read(query, table, sink);
        CqlSelect select = new CqlSelect(table, where, sink);
        if (!select.columns(query.range(1, from)) || !where.usable()) {
            return;
        }
        int order = query.find(from + 2, "order");
        int group = query.find(from + 2, "group");
        if (group >= 0 && query.is(group + 1, "by")) {
            select.group(clause(query, group));
        }
        if (order >= 0 && query.is(order + 1, "by")) {
            select.sort(clause(query, order));
        } else if (query.find(from + 2, "allow") < 0 && where.filtering(table)) {
            sink.report(Kind.FILTER, "Известный ключ и объявленные индексы не покрывают этот фильтр. "
                    + "Проверьте индексы в рабочей схеме и набор условий по ключу партиции. "
                    + "ALLOW FILTERING может потребовать чтения большого числа строк.");
        }
    }

    private static CqlTokens clause(CqlTokens query, int start) {
        return query.range(start + 2, query.until(start + 2, STOPS));
    }

    private boolean columns(CqlTokens fields) {
        if (fields.is(0, "json")) {
            fields = fields.after(0);
        }
        boolean distinct = fields.is(0, "distinct");
        if (distinct) {
            fields = fields.after(0);
        }
        Set<String> names = new HashSet<>();
        boolean known = true;
        for (CqlTokens item : fields.split(",")) {
            if (item.size() == 1 && item.is(0, "*")) {
                if (distinct) {
                    names.addAll(table.columns().keySet());
                }
                continue;
            }
            if (item.get(0).literal() && (item.size() == 1 || item.is(1, "as"))) {
                sink.report(Kind.SELECTION, "Для самостоятельного литерала в SELECT Cassandra требуется явный тип.");
                return false;
            }
            if (item.name(0).isEmpty() || item.size() > 1 && !item.is(1, "as")) {
                known = false;
                continue;
            }
            if (!column(item.name(0))) {
                return false;
            }
            names.add(item.name(0));
        }
        if (known && distinct && where.usable()) {
            if (names.stream().anyMatch(name -> !table.partition().contains(name) && !table.staticColumn(name))
                    || !where.partitions(table) && !names.containsAll(table.partition())
                    || table.clustering().stream().anyMatch(where::has)) {
                sink.report(Kind.DISTINCT, "DISTINCT допускает только ключ партиции и STATIC. "
                        + "При чтении диапазона партиций выберите все части ключа.");
                return false;
            }
        }
        return true;
    }

    private boolean column(String name) {
        if (name.isEmpty() || table.columns().containsKey(name)) {
            return true;
        }
        sink.report(Kind.COLUMN, "Выборка CQL обращается к колонке, которой нет в известном определении таблицы.");
        return false;
    }

    private void sort(CqlTokens order) {
        if (order.find(0, "ann") >= 0) {
            return;
        }
        List<CqlTokens> terms = order.split(",");
        for (CqlTokens term : terms) {
            if (term.name(0).isEmpty() || term.is(1, "(") || !column(term.name(0))) {
                return;
            }
        }
        if (!where.partitions(table)) {
            sink.report(Kind.PARTITION_ORDER, "Для ORDER BY в CQL ограничьте каждую часть ключа партиции "
                    + "равенством или IN.");
            return;
        }
        int position = 0;
        Boolean reversed = null;
        for (CqlTokens term : terms) {
            String name = term.name(0);
            position = next(table.clustering(), position, name);
            if (position < 0) {
                sink.report(Kind.SORT, "В ORDER BY перечислите кластеризующие колонки в порядке ключа. "
                        + "Пропустить можно поле, фиксированное равенством.");
                return;
            }
            boolean reverse = term.is(1, "desc") != table.descending().contains(name);
            if (reversed != null && reverse != reversed) {
                sink.report(Kind.SORT, "Направления ORDER BY должны совпадать с порядком кластеризации "
                        + "или быть обратными для всех выбранных полей.");
                return;
            }
            reversed = reverse;
        }
    }

    private void group(CqlTokens group) {
        List<String> key = new ArrayList<>(table.partition());
        key.addAll(table.clustering());
        int position = 0;
        for (CqlTokens term : group.split(",")) {
            if (term.name(0).isEmpty() || term.is(1, "(") || !column(term.name(0))) {
                return;
            }
            position = next(key, position, term.name(0));
            if (position < 0) {
                break;
            }
        }
        if (position < table.partition().size()) {
            sink.report(Kind.GROUP, "Проверьте порядок PRIMARY KEY в GROUP BY. Нельзя завершать группировку "
                    + "на неполном составном ключе партиции.");
        }
    }

    private int next(List<String> key, int position, String name) {
        for (int i = position; i < key.size(); i++) {
            if (name.equals(key.get(i))) {
                return i + 1;
            }
            if (!where.equal(key.get(i))) {
                break;
            }
        }
        return -1;
    }
}
