package ru.akvine.zond.rules.files;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Объекты, которых ещё не было перед началом текущего changeSet. Переименование сохраняет их происхождение. */
public final class NewMigrationObjects {
    private static final Pattern CONDITIONAL = Pattern.compile(
            "(?i)^(?:create (?:unlogged )?table |alter table [^ ]+ add (?:column )?)if not exists ");
    private static final Pattern QUALIFIED = Pattern.compile(
            "(?i)^(?:create(?: unlogged)?|alter|drop|rename) table (?:if (?:not )?exists )?(?:only )?([^ (]+\\.)");
    private static final Pattern TEMPORARY = Pattern.compile("(?i)^create (?:local |global )?temp(?:orary)? table "
            + "(?:if not exists )?(\"(?:[^\"]|\"\")++\"|[\\w$]+)(?= |\\(|$)");
    private static final Pattern SCHEMA = Pattern.compile(
            "(?i)^(?:set (?:local |session )?(?:search_path|schema)\\b|alter session set current_schema\\b|use )");

    private final Set<String> tables = new HashSet<>();
    private final Map<String, Set<String>> columns = new HashMap<>();

    public void begin(String sql, boolean nextChangeSet) {
        if (nextChangeSet || SCHEMA.matcher(sql).find()) {
            tables.clear();
            columns.clear();
        }
        // DbSchema исключает локальные таблицы из постоянной схемы, но в этой транзакции они видны.
        Matcher temporary = TEMPORARY.matcher(sql);
        if (temporary.find()) {
            tables.add(DbSchema.name(temporary.group(1)));
        }
    }

    public String prefix(String sql) {
        Matcher schema = QUALIFIED.matcher(sql);
        return schema.find() ? schema.group(1).toLowerCase(Locale.ROOT) : "";
    }

    public boolean createdTable(String target) {
        int dot = target.lastIndexOf('.');
        String schema = dot < 0 ? "" : target.substring(0, dot + 1).toLowerCase(Locale.ROOT);
        return tables.contains(schema + DbSchema.name(target));
    }

    public boolean fresh(DbSchema.Change change, String sql) {
        String table = prefix(sql) + change.table();
        return tables.contains(table) || change.column() != null
                && columns.getOrDefault(table, Set.of()).contains(change.column());
    }

    public void apply(DbSchema.Change change, String sql) {
        String schema = prefix(sql);
        String table = schema + change.table();
        switch (change.kind()) {
            case CREATE_TABLE -> {
                if (!CONDITIONAL.matcher(sql).find()) {
                    tables.add(table);
                }
            }
            case ADD_COLUMN -> {
                if (!CONDITIONAL.matcher(sql).find()) {
                    columns.computeIfAbsent(table, ignored -> new HashSet<>()).add(change.column());
                }
            }
            case DROP_TABLE -> {
                tables.remove(table);
                columns.remove(table);
            }
            case DROP_COLUMN -> {
                if (columns.containsKey(table)) {
                    columns.get(table).remove(change.column());
                }
            }
            case RENAME_TABLE -> {
                if (tables.remove(table)) {
                    tables.add(schema + change.value());
                }
                Set<String> moved = columns.remove(table);
                if (moved != null) {
                    columns.put(schema + change.value(), moved);
                }
            }
            case RENAME_COLUMN -> {
                Set<String> added = columns.get(table);
                if (added != null && added.remove(change.column())) {
                    added.add(change.value());
                }
            }
            default -> { }
        }
    }
}
