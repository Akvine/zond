package ru.akvine.zond.rules.files;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Проверки внутри одного CREATE TABLE. Состав таблицы не зависит от порядка файлов и последующих ALTER. */
public final class TableDefinitionChecks {
    private static final String NAME = "(?:[\\p{L}_][\\p{L}\\p{N}_$]*|\"[^\"]+\"|`[^`]+`|\\[[^]]+])";
    private static final Pattern IDENTIFIER = Pattern.compile(NAME);
    private static final Pattern KEY_PART = Pattern.compile("(?i)^(" + NAME + ")(?:\\s+(?:asc|desc))?$");
    private static final Pattern CONSTRAINT = Pattern.compile("(?i)^constraint\\s+(" + NAME + ")\\s+");
    private static final Pattern KEY = Pattern.compile(
            "(?i)^(primary\\s+key|foreign\\s+key|unique(?:\\s+(?:key|index))?|key|index)"
                    + "(?:\\s+" + NAME + ")?\\s*(?=\\()");
    private static final Pattern PRIMARY = Pattern.compile("(?i)\\bprimary\\s+key\\b");
    private static final Pattern REFERENCES = Pattern.compile(
            "(?i)\\breferences\\s+(?:" + NAME + "\\.)?" + NAME + "\\s*(?=\\()");
    private static final Pattern FOREIGN = Pattern.compile("(?i)\\bforeign\\s+key(?:\\s+" + NAME + ")?\\s*(?=\\()");

    private final Set<String> columns = new HashSet<>();
    private final Set<String> declarations = new HashSet<>();
    private final Set<String> constraints = new HashSet<>();
    private final Set<String> errors = new LinkedHashSet<>();
    private int primaryKeys;

    public static List<String> inspect(String statement) {
        TableDefinitionChecks checks = new TableDefinitionChecks();
        if (statement.regionMatches(true, 0, "alter", 0, 5)) {
            // В ALTER две стороны внешнего ключа должны иметь одинаковый размер независимо от схемы.
            for (String action : DbSchema.splitTopLevel(DbSchema.ddl(statement))) {
                checks.foreignKey(action);
            }
        } else {
            DbSchema.definitionOf(statement).filter(table -> !table.opaque()).ifPresent(checks::inspectTable);
        }
        return List.copyOf(checks.errors);
    }

    public void inspectTable(DbSchema.Definition table) {
        List<String> keys = new ArrayList<>();
        for (String part : table.parts()) {
            String definition = part.trim();
            if (DbSchema.isConstraint(definition)) {
                keys.add(definition);
            } else {
                int end = DbSchema.nameEnd(definition);
                if (end < 0 || !IDENTIFIER.matcher(definition.substring(0, end)).matches()) {
                    // Нестандартное объявление колонки. Нельзя утверждать, что некоторого имени нет.
                    return;
                }
                String column = definition.substring(0, end);
                if (!declarations.add(identifier(column))) {
                    errors.add("Колонка '" + column + "' объявлена повторно");
                }
                columns.add(DbSchema.name(column));
                if (PRIMARY.matcher(definition.substring(end)).find()) {
                    primaryKeys++;
                }
            }
        }
        for (String key : keys) {
            inspectKey(key);
        }
        if (primaryKeys > 1) {
            errors.add("Объявлено несколько первичных ключей. Для составного ключа перечислите колонки в одном PRIMARY KEY");
        }
    }

    public void inspectKey(String key) {
        Matcher constraint = CONSTRAINT.matcher(key);
        if (constraint.find()) {
            String name = constraint.group(1);
            if (!constraints.add(identifier(name))) {
                errors.add("Имя ограничения '" + name + "' уже занято");
            }
            key = key.substring(constraint.end());
        }
        Matcher match = KEY.matcher(key);
        if (!match.find()) {
            return;
        }
        String kind = match.group(1).toUpperCase(Locale.ROOT);
        if (kind.startsWith("PRIMARY")) {
            primaryKeys++;
        }
        List<String> names = keyColumns(key.substring(match.end()));
        Set<String> seen = new HashSet<>();
        for (String name : names) {
            if (!columns.contains(DbSchema.name(name))) {
                errors.add(kind + " ссылается на отсутствующую колонку '" + name + "'");
            } else if (!seen.add(identifier(name))) {
                errors.add("Колонка '" + name + "' повторяется в " + kind);
            }
        }
        if (kind.startsWith("FOREIGN")) {
            foreignKey(key);
        }
    }

    public void foreignKey(String definition) {
        Matcher local = FOREIGN.matcher(definition);
        if (!local.find()) {
            return;
        }
        Matcher reference = REFERENCES.matcher(definition);
        if (!reference.find(local.end())) {
            return;
        }
        List<String> source = keyColumns(definition.substring(local.end()));
        List<String> target = keyColumns(definition.substring(reference.end()));
        if (!source.isEmpty() && !target.isEmpty() && source.size() != target.size()) {
            errors.add("В FOREIGN KEY указано " + source.size() + " колонок, а в REFERENCES указано "
                    + target.size() + ". Число колонок должно совпадать");
        }
    }

    public static List<String> keyColumns(String definition) {
        int end = DbSchema.closingParenthesis(definition);
        if (end < 0) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (String part : DbSchema.splitTopLevel(definition.substring(1, end))) {
            Matcher column = KEY_PART.matcher(part.trim());
            if (!column.matches()) {
                // Функциональные индексы и выражения требуют анализа диалекта.
                return List.of();
            }
            names.add(column.group(1));
        }
        return names;
    }

    // Два экранированных имени могут различаться регистром.
    public static String identifier(String name) {
        return name.startsWith("\"") ? name : name.toLowerCase(Locale.ROOT);
    }
}
