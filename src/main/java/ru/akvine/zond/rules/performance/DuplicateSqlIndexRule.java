package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.MigrationCursor;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.support.MigrationHistory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class DuplicateSqlIndexRule extends AbstractContextRule {
    private static final String NAME = "[a-z_][\\w$]*(?:\\.[a-z_][\\w$]*)?";
    // Учитываем только целиком распознанную команду. Выражения, INCLUDE, WHERE и параметры хранения
    // могут менять смысл индекса даже при одинаковом списке основных колонок.
    private static final Pattern CREATE = Pattern.compile(
            "(?i)^create (unique )?index (?:concurrently )?(?:if not exists )?(" + NAME + ") on ("
                    + NAME + ")(?: using (\\w+))? ?\\(([^()]+)\\)$");
    private static final Pattern COLUMN = Pattern.compile("(?i)[a-z_][\\w$]*(?: (?:asc|desc))?(?: nulls (?:first|last))?");
    private static final Pattern DROP = Pattern.compile(
            "(?i)^drop index (?:concurrently )?(?:if exists )?(" + NAME + ")(?: on " + NAME + ")?(?: cascade| restrict)?$");
    private static final Pattern RESET_TABLE = Pattern.compile(
            "(?i)^(?:drop table|rename table|alter table) (?:if exists )?(?:only )?(" + NAME + ")"
                    + "(?:$| (?:cascade|restrict|to|rename|drop|alter|change)\\b)");
    private static final Pattern RESET_SCHEMA = Pattern.compile(
            "(?i)^(?:alter index|drop index|drop table|drop schema|use|set (?:local |session )?(?:search_path|schema)"
                    + "|alter session set current_schema)\\b");

    public record Definition(String table, boolean unique, String method, String columns, String condition) {
    }

    @Override
    public String code() {
        return RuleCodes.DUPLICATE_SQL_INDEX_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторное создание одинаковых индексов под разными именами в одной SQL-миграции";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (TextFile file : DbSchema.migrations(context)) {
            // Перевод из XML и YAML в SQL теряет часть параметров индекса.
            if (file.type() != TextFileType.SQL) {
                continue;
            }
            MigrationCursor cursor = new MigrationCursor(file);
            Map<Definition, Map<String, Integer>> active = new LinkedHashMap<>();
            for (SqlStatements.Statement statement : cursor.statements()) {
                cursor.advanceTo(statement.line());
                updateIndexes(active, statement, cursor.condition());
            }
            // При штатной замене старый индекс могут удалить только после построения нового.
            active.forEach((definition, names) -> {
                if (names.size() < 2) {
                    return;
                }
                Map.Entry<String, Integer> first = names.entrySet().iterator().next();
                names.forEach((name, line) -> {
                    if (!name.equals(first.getKey())) {
                        violations.add(violation(file.path(), line,
                                "Индекс '" + name + "' повторяет '" + first.getKey() + "' со строки " + first.getValue()
                                        + " на " + definition.table() + " (" + definition.columns() + "). Проверьте имя"
                                        + " таблицы. Лишний индекс занимает место и замедляет запись")
                                .withConfidence(Confidence.PROBABLE));
                    }
                });
            });
        }
        return MigrationHistory.soften(context, violations);
    }

    public void updateIndexes(Map<Definition, Map<String, Integer>> active, SqlStatements.Statement statement,
                              String condition) {
        String sql = statement.text();
        Matcher create = CREATE.matcher(sql);
        if (create.matches()) {
            String columns = normalizeColumns(create.group(5));
            if (!columns.isEmpty()) {
                String method = create.group(4) == null ? "" : create.group(4).toLowerCase(Locale.ROOT);
                Definition definition = new Definition(create.group(3).toLowerCase(Locale.ROOT),
                        create.group(1) != null, method, columns, condition);
                active.computeIfAbsent(definition, ignored -> new LinkedHashMap<>())
                        .putIfAbsent(DbSchema.name(create.group(2)), statement.line());
            }
            return;
        }
        if (active.isEmpty()) {
            return;
        }
        Matcher drop = DROP.matcher(sql);
        if (drop.matches()) {
            String name = DbSchema.name(drop.group(1));
            active.values().removeIf(names -> {
                names.remove(name);
                return names.isEmpty();
            });
            return;
        }
        Matcher reset = RESET_TABLE.matcher(sql);
        if (reset.find()) {
            String table = DbSchema.name(reset.group(1));
            active.keySet().removeIf(definition -> DbSchema.name(definition.table()).equals(table));
        } else if (RESET_SCHEMA.matcher(sql).find()) {
            active.clear();
        }
    }

    public String normalizeColumns(String raw) {
        List<String> columns = new ArrayList<>();
        for (String part : raw.split(",", -1)) {
            String column = part.trim();
            if (!COLUMN.matcher(column).matches()) {
                return "";
            }
            columns.add(column.toLowerCase(Locale.ROOT));
        }
        return String.join(", ", columns);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
