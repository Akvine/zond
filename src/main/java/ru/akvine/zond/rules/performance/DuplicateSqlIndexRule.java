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
import ru.akvine.zond.rules.files.FlywayVersion;
import ru.akvine.zond.rules.files.MigrationCursor;
import ru.akvine.zond.rules.files.PostgresMigrations;
import ru.akvine.zond.rules.files.SqlStatements;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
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
    private static final Pattern TABLE = Pattern.compile(
            "(?i)^create table (?:if not exists )?(" + NAME + ")(?= |\\(|$)");
    private static final Pattern DROP = Pattern.compile(
            "(?i)^drop index (?:concurrently )?(?:if exists )?(" + NAME + ")(?: on " + NAME + ")?(?: cascade| restrict)?$");
    private static final Pattern RESET_TABLE = Pattern.compile(
            "(?i)^(?:drop table|rename table|alter table) (?:if exists )?(?:only )?(" + NAME + ")"
                    + "(?:$| (?:cascade|restrict|to|rename|drop|alter|change)\\b)");
    private static final Pattern RESET_SCHEMA = Pattern.compile(
            "(?i)^(?:alter index|drop index|drop table|drop schema|use|set (?:local |session )?(?:search_path|schema)"
                    + "|alter session set current_schema)\\b");

    public record IndexSite(Path file, int line, String createdTable) {}

    public record Sequence(Path path, PostgresMigrations dialect) {}

    public record Definition(String table, boolean unique, String method, String columns, String condition) {
    }

    @Override
    public String code() {
        return RuleCodes.DUPLICATE_SQL_INDEX_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторное создание одинаковых индексов под разными именами в SQL-файле или последовательности миграций Flyway";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        PostgresMigrations application = PostgresMigrations.application(context);
        Map<Sequence, List<TextFile>> groups = new LinkedHashMap<>();
        for (TextFile file : DbSchema.migrations(context)) {
            if (file.type() != TextFileType.SQL) {
                continue;
            }
            Path path = file.path();
            if (FlywayVersion.inMigrationDirectory(path) && FlywayVersion.of(file).isPresent()) {
                path = path.getParent();
            }
            Sequence sequence = new Sequence(path, application.forFile(file));
            groups.computeIfAbsent(sequence, ignored -> new ArrayList<>()).add(file);
        }
        groups.forEach((sequence, files) -> {
            if (files.size() == 1 || strictlyOrdered(files)) {
                inspect(files, sequence.dialect(), violations);
            } else {
                // Повтор версии и переопределённый порядок не позволяют объединять историю разных файлов.
                for (TextFile file : files) {
                    inspect(List.of(file), sequence.dialect(), violations);
                }
            }
        });
        // Дублирующий индекс занимает место и после выкладки. Давность самого DDL здесь не меняет риск.
        return violations;
    }

    public boolean strictlyOrdered(List<TextFile> files) {
        FlywayVersion previous = null;
        for (TextFile file : files) {
            Optional<FlywayVersion> current = FlywayVersion.of(file);
            if (current.isEmpty() || previous != null && previous.compareTo(current.get()) >= 0) {
                return false;
            }
            previous = current.get();
        }
        return true;
    }

    public void inspect(List<TextFile> files, PostgresMigrations dialect, List<Violation> violations) {
        Map<Definition, Map<String, IndexSite>> active = new LinkedHashMap<>();
        for (TextFile file : files) {
            MigrationCursor cursor = new MigrationCursor(file);
            PostgresMigrations target = dialect;
            String createdTable = "";
            for (SqlStatements.Statement statement : cursor.statements()) {
                if (cursor.advanceTo(statement.line())) {
                    createdTable = "";
                    target = dialect.forChangeSet(file, cursor);
                }
                Matcher table = TABLE.matcher(statement.text());
                if (table.find()) {
                    createdTable = table.group(1).toLowerCase(Locale.ROOT);
                }
                IndexSite site = new IndexSite(file.path(), statement.line(), createdTable);
                updateIndexes(active, statement, cursor.condition(), target, site);
            }
        }
        // При штатной замене старый индекс могут удалить только после построения нового.
        active.forEach((definition, names) -> {
            if (names.size() < 2) {
                return;
            }
            Map.Entry<String, IndexSite> first = names.entrySet().iterator().next();
            names.forEach((name, site) -> {
                if (!name.equals(first.getKey())) {
                    String hint = !site.createdTable().isEmpty() && !site.createdTable().equals(definition.table())
                            ? " Ранее в том же наборе создана '" + site.createdTable()
                            + "'. Проверьте, для какой таблицы нужен индекс." : "";
                    String location = first.getValue().file().equals(site.file())
                            ? "со строки " + first.getValue().line()
                            : "из " + first.getValue().file().getFileName() + ":" + first.getValue().line();
                    violations.add(violation(site.file(), site.line(),
                            "Индекс '" + name + "' повторяет '" + first.getKey() + "' " + location
                                    + " на " + definition.table() + " (" + definition.columns() + ")." + hint
                                    + " Лишний индекс занимает место и замедляет запись")
                            .withConfidence(Confidence.PROBABLE));
                }
            });
        });
    }

    public void updateIndexes(Map<Definition, Map<String, IndexSite>> active, SqlStatements.Statement statement,
                              String condition, PostgresMigrations target, IndexSite site) {
        String sql = statement.text();
        Matcher create = CREATE.matcher(sql);
        if (create.matches()) {
            String method = create.group(4) == null ? "" : create.group(4).toLowerCase(Locale.ROOT);
            boolean btree = target == PostgresMigrations.POSTGRES && (method.isEmpty() || method.equals("btree"));
            String columns = normalizeColumns(create.group(5), btree);
            if (!columns.isEmpty()) {
                Definition definition = new Definition(create.group(3).toLowerCase(Locale.ROOT),
                        create.group(1) != null, btree ? "btree" : method, columns, condition);
                active.computeIfAbsent(definition, ignored -> new LinkedHashMap<>())
                        .putIfAbsent(DbSchema.name(create.group(2)), site);
            }
            return;
        }
        if (active.isEmpty()) {
            return;
        }
        Matcher drop = DROP.matcher(sql);
        if (drop.matches()) {
            String name = DbSchema.name(drop.group(1));
            String index = drop.group(1).toLowerCase(Locale.ROOT);
            int dot = index.lastIndexOf('.');
            active.entrySet().removeIf(entry -> {
                String table = entry.getKey().table();
                if (dot >= 0 && table.contains(".") && !table.startsWith(index.substring(0, dot + 1))) {
                    return false;
                }
                entry.getValue().remove(name);
                return entry.getValue().isEmpty();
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

    public String normalizeColumns(String raw, boolean postgresBtree) {
        List<String> columns = new ArrayList<>();
        for (String part : raw.split(",", -1)) {
            String column = part.trim();
            if (!COLUMN.matcher(column).matches()) {
                return "";
            }
            column = column.toLowerCase(Locale.ROOT);
            columns.add(postgresBtree ? normalizePostgresOrder(column) : column);
        }
        return String.join(", ", columns);
    }

    /** Для B-tree PostgreSQL по умолчанию ASC NULLS LAST, для DESC — NULLS FIRST. */
    public String normalizePostgresOrder(String column) {
        int space = column.indexOf(' ');
        if (space < 0) {
            return column;
        }
        String name = column.substring(0, space);
        String order = column.substring(space + 1);
        return switch (order) {
            case "asc", "nulls last", "asc nulls last" -> name;
            case "desc nulls first" -> name + " desc";
            case "asc nulls first" -> name + " nulls first";
            default -> column;
        };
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
