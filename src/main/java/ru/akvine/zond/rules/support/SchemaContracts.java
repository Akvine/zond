package ru.akvine.zond.rules.support;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.FlywayVersion;
import ru.akvine.zond.rules.files.SqlStatements;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Сверяет обращения приложения с итоговой схемой, а команды миграции со схемой до выполнения команды. */
public final class SchemaContracts {
    public enum Kind {
        UNKNOWN_SQL_COLUMN,
        OBSOLETE_SQL_COLUMN,
        OBSOLETE_SQL_TABLE,
        WRITE_SHAPE,
        NULL_COMPARISON
    }

    public record Problem(Kind kind, Path file, int line, String detail) {
    }

    public record Index(List<Problem> problems) {
    }

    public record ColumnKey(String table, String column) {
    }

    private static final Pattern COMMAND = Pattern.compile("(?i)^(select|update|delete|insert|with)\\b");
    private final Map<ColumnKey, String> removed = new HashMap<>();
    private final Map<Path, FlywayVersion> versions = new HashMap<>();
    private final List<Problem> problems = new ArrayList<>();

    private SchemaContracts() {
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        // Построители разных индексов не должны рекурсивно заходить в computeIfAbsent одной карты.
        List<SqlSources.Query> queries = SqlSources.of(context);
        DbSchema schema = DbSchema.of(context);
        Index index = context.indexes().module(Index.class,
                () -> new SchemaContracts().analyze(context, schema, queries));
        for (Problem problem : index.problems()) {
            if (problem.kind() == kind) {
                scan.report(problem.file(), problem.line(), problem.detail());
            }
        }
    }

    public Index analyze(ScanContext context, DbSchema schema, List<SqlSources.Query> queries) {
        List<TextFile> migrations = schema.orderedMigrations();
        for (TextFile migration : migrations) {
            FlywayVersion.of(migration).ifPresent(version -> versions.put(migration.path(), version));
        }
        schema.replayChanges((file, cursor, statement, state, changes) -> migration(file, statement, state, changes));
        for (SqlSources.Query query : queries) {
            DbSchema visible = query.node().map(schema::visibleFrom).orElse(schema);
            check(query, visible, false);
        }
        return new Index(problems.stream().distinct().toList());
    }

    public void migration(TextFile file, SqlStatements.Statement statement, DbSchema schema, List<DbSchema.Change> changes) {
        for (DbSchema.Change change : changes) {
            ColumnKey key = new ColumnKey(change.table(), change.column());
            switch (change.kind()) {
                case DROP_COLUMN -> removed.put(key, "колонка удалена");
                case RENAME_COLUMN -> {
                    removed.put(key, "новое имя " + change.value());
                    removed.remove(new ColumnKey(change.table(), change.value()));
                }
                case ADD_COLUMN -> {
                    removed.remove(key);
                    for (DbSchema.Column column : change.columns()) {
                        removed.remove(new ColumnKey(change.table(), column.name()));
                    }
                }
                case DROP_TABLE, CREATE_TABLE -> removed.keySet().removeIf(k -> k.table().equals(change.table()));
                default -> {
                    // Прочие изменения не удаляют имена колонок.
                }
            }
        }
        String sql = statement.text();
        if (COMMAND.matcher(sql).find() && !sql.contains("${")) {
            check(new SqlSources.Query(file.path(), statement.line(), sql, Optional.empty(), true), schema, true);
        }
    }

    public void check(SqlSources.Query query, DbSchema schema, boolean migration) {
        SqlTokens tokens = SqlTokens.parse(query.text());
        if (!tokens.singleStatement()) {
            return;
        }
        SqlDml.nullComparison(tokens).ifPresent(detail -> report(query, Kind.NULL_COMPARISON, detail));
        if (!query.nativeSql()) {
            return;
        }
        SqlDml.invalidInsert(tokens).ifPresent(detail -> report(query, Kind.WRITE_SHAPE, detail));
        Set<String> missing = new LinkedHashSet<>();
        Set<String> obsolete = new LinkedHashSet<>();
        new SqlColumns(tokens).references().forEach((name, fields) -> {
            schema.findDeclaredTable(name)
                    .filter(table -> !table.isOpaque())
                    .filter(table -> !migration || knownOrder(table.file(), query.file()))
                    .ifPresent(table -> collect(table, fields, missing, obsolete));
            schema.removedTable(name)
                    .filter(removal -> !migration || knownOrder(removal.file(), query.file()))
                    .ifPresent(removal -> {
                        String change = removal.replacement().isEmpty()
                                ? "удалена" : "переименована в '" + removal.replacement() + "'";
                        report(query, Kind.OBSOLETE_SQL_TABLE, "Таблица '" + name + "' " + change
                                + " в " + removal.file().getFileName() + ":" + removal.line());
                    });
        });
        if (!missing.isEmpty()) {
            report(query, Kind.UNKNOWN_SQL_COLUMN, String.join(", ", missing));
        }
        if (!obsolete.isEmpty()) {
            report(query, Kind.OBSOLETE_SQL_COLUMN, String.join(", ", obsolete));
        }
    }

    public boolean knownOrder(Path create, Path use) {
        if (create.equals(use)) {
            return true;
        }
        FlywayVersion first = versions.get(create);
        FlywayVersion second = versions.get(use);
        return first != null && second != null && Objects.equals(create.getParent(), use.getParent())
                && first.compareTo(second) < 0;
    }

    public void collect(DbSchema.Table table, Set<String> fields, Set<String> missing, Set<String> obsolete) {
        for (String field : fields) {
            if (table.findDeclaredColumn(field).isPresent()) {
                continue;
            }
            String change = removed.get(new ColumnKey(table.name(), field));
            String reference = table.name() + "." + field;
            if (change == null) {
                missing.add(reference);
            } else {
                obsolete.add(reference + " (" + change + ")");
            }
        }
    }

    public void report(SqlSources.Query query, Kind kind, String detail) {
        problems.add(new Problem(kind, query.file(), query.line(), detail));
    }
}
