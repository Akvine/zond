package ru.akvine.zond.rules.support;

import ru.akvine.zond.parsers.YamlNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static ru.akvine.zond.rules.support.PostgresMeasurement.number;

/** Снимок pg_stat_user_tables. Кумулятивные счётчики принадлежат таблице и не измеряют один запрос. */
public final class PostgresTableStats {
    private final Map<Relation, Optional<Sample>> relations = new HashMap<>();

    public record Relation(String schema, String table) {
    }

    public record Sample(long liveRows, long deadRows, long changed) {
        public boolean highChurn() {
            return liveRows > 0 && changed >= 100_000 && changed * 2 >= liveRows;
        }

        public boolean highDeadShare() {
            return liveRows > 0 && deadRows >= 100_000 && deadRows * 2 >= liveRows;
        }
    }

    public PostgresTableStats(YamlNode tables) {
        for (YamlNode table : tables.items()) {
            String name = table.get("relname").text();
            String schema = table.get("schemaname").text();
            if (name.isBlank() || schema.isBlank()) {
                continue;
            }
            Sample sample = new Sample(count(table, "n_live_tup"), count(table, "n_dead_tup"),
                    count(table, "n_mod_since_analyze"));
            add(new Relation(schema, name), sample);
            add(new Relation("", name), sample);
        }
    }

    public void add(Relation key, Sample sample) {
        relations.merge(key, Optional.of(sample), (left, right) -> Optional.empty());
    }

    public Optional<Sample> find(YamlNode operator) {
        if (relations.isEmpty()) {
            return Optional.empty();
        }
        String name = operator.get("Relation Name").text();
        String schema = operator.get("Schema").text();
        if (name.isBlank() || operator.get("Schema").exists() && schema.isBlank()) {
            return Optional.empty();
        }
        return relations.getOrDefault(new Relation(schema, name), Optional.empty());
    }

    public static long count(YamlNode row, String name) {
        double value = number(row, name);
        return value >= 0 && value == (long) value ? (long) value : -1;
    }
}
