package ru.akvine.zond.rules.support.cql;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Схема одной таблицы в пространстве ключей. Порядок частей ключа существенен. */
public record CqlTable(Name name, Map<String, Column> columns, List<String> partition,
                       List<String> clustering, Set<String> descending, Set<String> indexed, boolean counters) {
    public record Column(CqlType type, boolean staticColumn) {
    }

    public record Name(String keyspace, String table) {
        public static Name of(CqlTokens tokens, int index, String keyspace) {
            return tokens.is(index + 1, ".") ? new Name(tokens.name(index), tokens.name(index + 2))
                    : new Name(keyspace, tokens.name(index));
        }

        public static int end(CqlTokens tokens, int index) {
            return index + (tokens.is(index + 1, ".") ? 3 : 1);
        }
    }

    public CqlTable {
        columns = Map.copyOf(columns);
        partition = List.copyOf(partition);
        clustering = List.copyOf(clustering);
        descending = Set.copyOf(descending);
        indexed = Set.copyOf(indexed);
    }

    public boolean primary(String column) {
        return partition.contains(column) || clustering.contains(column);
    }

    public CqlType type(String column) {
        Column field = columns.get(column);
        return field == null ? CqlType.UNKNOWN : field.type();
    }

    public boolean staticColumn(String column) {
        Column field = columns.get(column);
        return field != null && field.staticColumn();
    }

    public CqlTable withIndex(String column) {
        Set<String> indices = new HashSet<>(indexed);
        indices.add(column);
        return new CqlTable(name, columns, partition, clustering, descending, indices, counters);
    }

    public CqlTable withColumns(Map<String, Column> changed) {
        return new CqlTable(name, changed, partition, clustering, descending, indexed, counters);
    }
}
