package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.TextFile;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Известные ограничения длины в одной цепочке версий. Не смешиваем схемы соседних модулей и диалектов. */
public final class StringColumnHistory {
    private static final Pattern TYPE = Pattern.compile(
            "(varchar2?|character varying)\\s*\\(\\s*(\\d{1,9})\\s*(byte|char)?\\s*\\)");
    private static final Pattern SIMPLE_TABLE = Pattern.compile(
            "(?i)^(?:create|alter|drop) table (\\w+)(?= |\\(|$)");
    private static final Pattern CONDITIONAL_DDL = Pattern.compile(
            "(?i)^(?:create table|alter table \\w+ add(?: column)?) if not exists ");
    private static final Pattern SCHEMA_SWITCH = Pattern.compile(
            "(?i)^(?:use |set (?:local |session )?(?:search_path|schema)\\b|alter session set current_schema\\b)");

    public record StringType(String name, int length, String unit) {
    }

    private final Map<String, Map<String, StringType>> tables = new HashMap<>();
    private final String dialect;

    public StringColumnHistory(TextFile file) {
        this(SqlDialects.of(file.path()).orElse(""));
    }

    public StringColumnHistory(String dialect) {
        this.dialect = dialect;
    }

    public static String dialect(MigrationPlan.Script script) {
        String fallback = switch (script.filters().database()) {
            case "postgresql" -> SqlDialects.POSTGRES;
            case "oracle", "mysql", "mariadb", "mssql", "h2" -> script.filters().database();
            default -> "";
        };
        return SqlDialects.of(script.file().path()).orElse(fallback);
    }

    public String previous(DbSchema.Change change) {
        if (change.kind() != DbSchema.Kind.CHANGE_TYPE) {
            return "";
        }
        StringType type = tables.getOrDefault(change.table(), Map.of()).get(change.column());
        if (type == null) {
            return "";
        }
        String unit = type.unit().isBlank() ? "" : " " + type.unit();
        return " Предыдущий тип — " + type.name() + "(" + type.length() + unit + ").";
    }

    public void beginStatement(String sql, boolean recognized) {
        if (SCHEMA_SWITCH.matcher(sql).find()) {
            tables.clear();
        } else if (!recognized && sql.regionMatches(true, 0, "alter table ", 0, 12)) {
            Matcher unknown = SIMPLE_TABLE.matcher(sql);
            if (unknown.find()) {
                tables.remove(DbSchema.name(unknown.group(1)));
            } else {
                tables.clear();
            }
        }
    }

    /** Применяет очередное изменение. Возвращает true только для доказанного расширения строкового типа. */
    public boolean apply(DbSchema.Change change, String sql, boolean conditional) {
        String table = change.table();
        String column = change.column();
        if (change.kind() == DbSchema.Kind.ADD_INDEX || change.kind() == DbSchema.Kind.ADD_UNIQUE
                || change.kind() == DbSchema.Kind.DROP_KEY) {
            return false;
        }
        // DbSchema снимает кавычки и отбрасывает схему. Для сравнения длин такой потери точности допускать нельзя.
        if ((column != null && column.startsWith("(")) || !SIMPLE_TABLE.matcher(sql).find()
                || sql.indexOf('"') >= 0 || sql.indexOf('[') >= 0
                || sql.indexOf('`') >= 0) {
            tables.remove(table);
            return false;
        }
        Map<String, StringType> columns = tables.get(table);
        switch (change.kind()) {
            case CREATE_TABLE, ADD_COLUMN -> {
                if (change.kind() == DbSchema.Kind.CREATE_TABLE) {
                    tables.remove(table);
                }
                boolean certain = !conditional && !CONDITIONAL_DDL.matcher(sql).find();
                for (DbSchema.Column declared : change.columns()) {
                    remember(table, declared.name(), certain ? parse(declared.type()) : null);
                }
            }
            case DROP_TABLE -> tables.remove(table);
            case RENAME_TABLE -> {
                tables.remove(table);
                tables.remove(change.value());
                if (!conditional && columns != null) {
                    tables.put(change.value(), columns);
                }
            }
            case DROP_COLUMN -> remember(table, column, null);
            case RENAME_COLUMN -> {
                StringType old = columns == null ? null : columns.remove(column);
                remember(table, change.value(), conditional ? null : old);
            }
            case CHANGE_TYPE -> {
                StringType old = columns == null ? null : columns.get(column);
                StringType target = conditional ? null : parse(change.value());
                remember(table, column, target);
                // MODIFY с дополнительными ограничениями и TYPE ... USING могут менять больше, чем длину.
                int start = sql.length() - change.value().length();
                return old != null && target != null
                        && sql.regionMatches(true, start, change.value(), 0, change.value().length())
                        && old.name().equals(target.name()) && old.unit().equals(target.unit())
                        && target.length() >= old.length();
            }
            default -> {
                // Индексы и ограничения не меняют длину строки.
            }
        }
        return false;
    }

    public void remember(String table, String column, StringType type) {
        if (type != null) {
            tables.computeIfAbsent(table, ignored -> new HashMap<>()).put(column, type);
        } else if (tables.containsKey(table)) {
            tables.get(table).remove(column);
        }
    }

    public StringType parse(String type) {
        Matcher matcher = TYPE.matcher(type);
        if (!matcher.matches()) {
            return null;
        }
        String name = matcher.group(1);
        if (dialect.equals("oracle") && name.equals("varchar")) {
            name = "varchar2";
        }
        // Без диалекта обычный VARCHAR неоднозначен. Например, MODIFY в MySQL может снять NOT NULL.
        // Переход на расширенный размер VARCHAR2 также требует отдельной проверки настроек Oracle.
        int length = Integer.parseInt(matcher.group(2));
        if (name.equals("varchar2")) {
            if (length > 4000 || (!dialect.isEmpty() && !dialect.equals("oracle"))) {
                return null;
            }
        } else if (!dialect.equals(SqlDialects.POSTGRES)) {
            return null;
        }
        String unit = matcher.group(3);
        return new StringType(name, length, unit == null ? "" : unit);
    }
}
