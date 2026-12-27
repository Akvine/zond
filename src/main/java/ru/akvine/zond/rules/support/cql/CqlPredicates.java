package ru.akvine.zond.rules.support.cql;

import ru.akvine.zond.rules.support.cql.CqlChecks.Kind;
import ru.akvine.zond.rules.support.cql.CqlChecks.Sink;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Предикаты WHERE. Для выбора модели ключа отличаем равенство, IN и две стороны диапазона. */
public final class CqlPredicates {
    private static final Set<String> END = Set.of("group", "order", "limit", "per", "allow", "if", "bypass");
    private static final Set<String> RELATIONS = Set.of("=", "in", "<", "<=", ">", ">=", "contains");
    private final Map<String, Set<String>> restrictions = new LinkedHashMap<>();
    private boolean complete = true;
    private boolean invalid;

    private CqlPredicates() {
    }

    public static CqlPredicates read(CqlTokens query, CqlTable table, Sink sink) {
        CqlPredicates result = new CqlPredicates();
        int where = query.find(1, "where");
        if (where < 0) {
            return result;
        }
        CqlTokens clause = query.range(where + 1, query.until(where + 1, END));
        for (CqlTokens term : clause.split("and")) {
            result.restrict(term, table, sink);
            if (result.invalid) {
                break;
            }
        }
        return result;
    }

    private void restrict(CqlTokens term, CqlTable table, Sink sink) {
        String column = term.name(0);
        String op = term.symbol(1);
        if (column.isEmpty() || !RELATIONS.contains(op)) {
            complete = false;
            return;
        }
        if (!table.columns().containsKey(column)) {
            sink.report(Kind.COLUMN, "Условие WHERE обращается к колонке, которой нет в известной схеме Cassandra.");
            invalid = true;
            return;
        }
        CqlType type = table.type(column);
        Set<String> existing = restrictions.computeIfAbsent(column, key -> new HashSet<>());
        if (op.equals("contains")) {
            boolean key = term.is(2, "key");
            if (type != CqlType.UNKNOWN && (!type.collection() || key && !type.name().equals("map"))) {
                sink.report(Kind.CONTAINS, "CONTAINS применяется к коллекциям, CONTAINS KEY только к map.");
                invalid = true;
                return;
            }
            existing.add(op);
            int position = !key && type.name().equals("map") ? 1 : 0;
            invalid = !CqlValues.check(term.after(key ? 2 : 1), type.part(position), sink);
            return;
        }
        String side = op.length() == 2 && !op.equals("in") ? op.substring(0, 1) : op;
        if (!existing.isEmpty() && (existing.contains(side) || existing.contains("=") || side.equals("="))) {
            sink.report(Kind.PREDICATE, "Одна колонка CQL ограничена несовместимыми равенствами "
                    + "или повторяющейся границей диапазона.");
            invalid = true;
            return;
        }
        existing.add(side);
        if (!op.equals("in")) {
            invalid = !CqlValues.check(term.after(1), type, sink);
        } else if (term.is(2, "(") && term.close(2) == term.size() - 1) {
            for (CqlTokens item : term.after(1).inside().split(",")) {
                if (!CqlValues.check(item, type, sink)) {
                    invalid = true;
                    return;
                }
            }
        }
    }

    public boolean usable() {
        return complete && !invalid;
    }

    public boolean equal(String column) {
        return restrictions.getOrDefault(column, Set.of()).contains("=");
    }

    public boolean has(String column) {
        return restrictions.containsKey(column);
    }

    public boolean point(String column) {
        return equal(column) || restrictions.getOrDefault(column, Set.of()).contains("in");
    }

    public boolean partitions(CqlTable table) {
        return table.partition().stream().allMatch(this::point);
    }

    public boolean followsClustering(CqlTable table) {
        boolean skippedOrRange = false;
        for (String column : table.clustering()) {
            if (has(column) && skippedOrRange) {
                return false;
            }
            skippedOrRange = !point(column);
        }
        return true;
    }

    public boolean regular(CqlTable table) {
        return restrictions.keySet().stream().anyMatch(column -> !table.primary(column));
    }

    public boolean filtering(CqlTable table) {
        if (restrictions.isEmpty() || restrictions.keySet().stream().anyMatch(table.indexed()::contains)) {
            return false;
        }
        return !partitions(table) || regular(table) || !followsClustering(table)
                || table.clustering().stream().anyMatch(key -> restrictions.getOrDefault(key, Set.of()).contains("contains"));
    }
}
