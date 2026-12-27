package ru.akvine.zond.rules.support.cql;

import ru.akvine.zond.rules.support.cql.CqlChecks.Kind;
import ru.akvine.zond.rules.support.cql.CqlChecks.Sink;
import ru.akvine.zond.rules.support.cql.CqlTable.Column;
import ru.akvine.zond.rules.support.cql.CqlTable.Name;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Разбирает объявление таблицы в два прохода. PRIMARY KEY может предшествовать своим колонкам. */
public final class CqlTableDefinition {
    private static final Set<String> COLUMN_OPTIONS = Set.of("static", "primary", "mask", "check");
    private final Map<String, Column> columns = new LinkedHashMap<>();
    private final List<String> partition = new ArrayList<>();
    private final List<String> clustering = new ArrayList<>();
    private final Set<String> descending = new HashSet<>();
    private final Sink sink;
    private int primaryKeys;
    private boolean valid = true;

    private CqlTableDefinition(Sink sink) {
        this.sink = sink;
    }

    public static Optional<CqlTable> create(Name table, CqlTokens body, Sink sink) {
        if (!body.is(0, "(") || body.close(0) == body.size()) {
            return Optional.empty();
        }
        CqlTableDefinition declaration = new CqlTableDefinition(sink);
        int close = body.close(0);
        for (CqlTokens part : body.range(1, close).typeParts()) {
            declaration.add(part);
        }
        return declaration.build(table, body.after(close));
    }

    private void add(CqlTokens part) {
        if (part.is(0, "primary") && part.is(1, "key") && part.is(2, "(")) {
            primaryKeys++;
            List<CqlTokens> key = part.range(3, part.close(2)).split(",");
            if (key.isEmpty()) {
                return;
            }
            CqlTokens first = key.get(0);
            if (first.is(0, "(")) {
                for (CqlTokens member : first.inside().split(",")) {
                    partition.add(member.name(0));
                }
            } else {
                partition.add(first.name(0));
            }
            for (int i = 1; i < key.size(); i++) {
                clustering.add(key.get(i).name(0));
            }
            return;
        }
        String name = part.name(0);
        if (name.isEmpty() || part.size() < 2) {
            valid = false;
            return;
        }
        if (columns.putIfAbsent(name, column(part, sink)) != null) {
            error(Kind.DUPLICATE, "Одна колонка CQL объявлена дважды. Имена без кавычек регистронезависимы.");
        }
        int primary = part.find(1, "primary");
        if (primary >= 0 && part.is(primary + 1, "key")) {
            primaryKeys++;
            partition.add(name);
        }
    }

    public static Column column(CqlTokens declaration, Sink sink) {
        int end = declaration.until(1, COLUMN_OPTIONS);
        CqlType type = CqlType.parse(declaration.range(1, end), sink);
        return new Column(type, declaration.find(1, "static") >= 0);
    }

    private Optional<CqlTable> build(Name name, CqlTokens options) {
        if (primaryKeys != 1 || partition.isEmpty()) {
            error(Kind.PRIMARY, "Таблице Cassandra нужен один PRIMARY KEY. Для составного ключа перечислите его части вместе.");
            return Optional.empty();
        }
        Set<String> keys = new HashSet<>();
        for (String column : partition) {
            key(column, keys);
        }
        for (String column : clustering) {
            key(column, keys);
        }
        boolean counters = false;
        boolean ordinary = false;
        for (Map.Entry<String, Column> entry : columns.entrySet()) {
            if (keys.contains(entry.getKey())) {
                continue;
            }
            Column column = entry.getValue();
            if (column.staticColumn() && clustering.isEmpty()) {
                error(Kind.STATIC, "При отсутствии кластеризующих колонок STATIC недопустим.");
            }
            counters |= column.type().counter();
            ordinary |= !column.type().counter();
        }
        if (ordinary && counters) {
            error(Kind.MIXED_COUNTERS, "Все неключевые поля таблицы со счётчиками должны иметь тип counter.");
        }
        order(options);
        int ttl = options.find(0, "default_time_to_live");
        if (ttl >= 0 && options.is(ttl + 1, "=")) {
            CqlLimits.ttl(options.after(ttl + 1), counters, true, sink);
        }
        return valid ? Optional.of(new CqlTable(name, columns, partition, clustering, descending, Set.of(), counters))
                : Optional.empty();
    }

    private void key(String name, Set<String> keys) {
        Column column = columns.get(name);
        if (column == null || !keys.add(name)) {
            error(Kind.KEY_COLUMN, "В PRIMARY KEY указана необъявленная или повторяющаяся колонка.");
        } else if (column.staticColumn()) {
            error(Kind.STATIC, "Колонка STATIC не может входить в PRIMARY KEY.");
        } else if (column.type().invalidKey()) {
            error(Kind.KEY_TYPE, "В PRIMARY KEY недопустимы counter, duration и незамороженные коллекции.");
        }
    }

    private void order(CqlTokens options) {
        int start = options.find(0, "clustering");
        if (start < 0 || !options.is(start + 1, "order") || !options.is(start + 2, "by")
                || !options.is(start + 3, "(")) {
            return;
        }
        int position = 0;
        for (CqlTokens item : options.range(start + 4, options.close(start + 3)).split(",")) {
            if (position == clustering.size() || !item.name(0).equals(clustering.get(position++))) {
                error(Kind.CLUSTERING, "В CLUSTERING ORDER BY перечислите начало списка кластеризующих колонок "
                        + "в порядке объявления PRIMARY KEY.");
                return;
            }
            if (item.is(1, "desc")) {
                descending.add(item.name(0));
            }
        }
    }

    private void error(Kind kind, String detail) {
        valid = false;
        sink.report(kind, detail);
    }
}
