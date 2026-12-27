package ru.akvine.zond.rules.support.cql;

import ru.akvine.zond.rules.support.cql.CqlChecks.Kind;
import ru.akvine.zond.rules.support.cql.CqlChecks.Sink;
import ru.akvine.zond.rules.support.cql.CqlTable.Column;
import ru.akvine.zond.rules.support.cql.CqlTable.Name;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Текущее состояние схемы. При неоднозначном повторном CREATE либо неизвестном
 * преобразовании не переносим старые поля в последующие запросы. */
public final class CqlSchema {
    private final Map<Name, CqlTable> tables = new HashMap<>();
    private final Map<String, Set<Name>> names = new HashMap<>();

    public void apply(CqlTokens statement, String keyspace, Sink sink) {
        String command = statement.symbol(0);
        if (statement.is(1, "table") || statement.is(1, "columnfamily")) {
            int start = statement.is(2, "if") ? (statement.is(3, "not") ? 5 : 4) : 2;
            Name name = Name.of(statement, start, keyspace);
            if (name.table().isBlank()) {
                return;
            }
            CqlTokens body = statement.range(Name.end(statement, start), statement.size());
            switch (command) {
                case "create" -> {
                    Optional<CqlTable> table = CqlTableDefinition.create(name, body, sink);
                    Set<Name> candidates = names.computeIfAbsent(name.table(), ignored -> new HashSet<>());
                    if (!candidates.add(name) || table.isEmpty()) {
                        tables.remove(name);
                    } else {
                        tables.put(name, table.get());
                    }
                }
                case "alter" -> alter(name, body, sink);
                case "drop" -> {
                    tables.remove(name);
                    Set<Name> candidates = names.get(name.table());
                    if (candidates != null) {
                        candidates.remove(name);
                    }
                }
                default -> {
                }
            }
        } else if (command.equals("create") && (statement.is(1, "index")
                || statement.is(1, "custom") && statement.is(2, "index"))) {
            index(statement, keyspace);
        }
    }

    public Optional<CqlTable> resolve(Name name) {
        if (!name.keyspace().isEmpty()) {
            return Optional.ofNullable(tables.get(name));
        }
        Set<Name> candidates = names.getOrDefault(name.table(), Set.of());
        if (candidates.size() != 1) {
            return Optional.empty();
        }
        return Optional.ofNullable(tables.get(candidates.iterator().next()));
    }

    private void index(CqlTokens statement, String keyspace) {
        int on = statement.find(2, "on");
        if (on < 0) {
            return;
        }
        Name name = Name.of(statement, on + 1, keyspace);
        int start = Name.end(statement, on + 1);
        CqlTable table = tables.get(name);
        if (table == null || !statement.is(start, "(")) {
            return;
        }
        String column = statement.name(statement.is(start + 2, "(") ? start + 3 : start + 1);
        if (table.columns().containsKey(column)) {
            tables.put(name, table.withIndex(column));
        }
    }

    private void alter(Name name, CqlTokens action, Sink sink) {
        CqlTable table = tables.get(name);
        if (action.is(0, "with")) {
            int ttl = action.find(1, "default_time_to_live");
            if (ttl >= 0 && action.is(ttl + 1, "=")) {
                CqlLimits.ttl(action.after(ttl + 1), table != null && table.counters(), true, sink);
            }
            return;
        }
        if (action.is(0, "add")) {
            CqlTokens fields = action.after(action.is(1, "if") ? 3 : 0);
            if (fields.is(0, "(")) {
                fields = fields.inside();
            }
            Map<String, Column> columns = table == null ? new LinkedHashMap<>() : new LinkedHashMap<>(table.columns());
            for (CqlTokens field : fields.typeParts()) {
                Column column = CqlTableDefinition.column(field, sink);
                if (field.name(0).isEmpty()) {
                    tables.remove(name);
                    return;
                }
                if (table != null && column.staticColumn() && table.clustering().isEmpty()) {
                    sink.report(Kind.STATIC, "В таблицу без кластеризующих колонок нельзя добавить STATIC.");
                }
                if (table != null && column.type().counter() != table.counters()) {
                    sink.report(Kind.MIXED_COUNTERS, "Тип новой колонки несовместим с режимом счётчиков таблицы.");
                }
                columns.put(field.name(0), column);
            }
            if (table != null) {
                tables.put(name, table.withColumns(columns));
            }
        } else if (table != null && action.is(0, "drop") && !action.is(1, "compact")) {
            Map<String, Column> columns = new LinkedHashMap<>(table.columns());
            CqlTokens fields = action.after(action.is(1, "if") ? 2 : 0);
            if (fields.is(0, "(")) {
                fields = fields.range(1, fields.close(0));
            }
            for (CqlTokens field : fields.split(",")) {
                if (table.primary(field.name(0))) {
                    tables.remove(name);
                    return;
                }
                columns.remove(field.name(0));
            }
            tables.put(name, table.withColumns(columns));
        } else {
            tables.remove(name);
        }
    }
}
