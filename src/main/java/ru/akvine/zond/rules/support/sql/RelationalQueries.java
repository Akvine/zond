package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.JdbcDatabases;
import ru.akvine.zond.rules.files.MigrationCursor;
import ru.akvine.zond.rules.files.SqlDialects;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SqlSources;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Общий анализатор SQL из DAO, репозиториев и миграций. Индекс сохраняет только итоговые предупреждения. */
public final class RelationalQueries {
    private static final Pattern INTERESTING = Pattern.compile("(?i)\\b(?:select|update|conflict|concurrently)\\b");

    public enum Kind {
        AGGREGATE, WINDOW, COUNT_CASE, LAST_VALUE, COUNT_OUTER, OUTER_FILTER, JOIN_SUM,
        NOT_IN, SCALAR, DISTINCT_ORDER, GROUPING, SET_WIDTH, SUBQUERY_WIDTH,
        ROW_LOCK, CONFLICT_KEY, UPSERT_REPEAT, UPDATE_FROM, RECURSION, CONCURRENT_INDEX, SET_TARGET
    }

    public record Problem(Kind kind, Path file, int line, String detail) {
    }

    public record Index(List<Problem> problems) {
    }

    private final Set<Problem> problems = new LinkedHashSet<>();
    private final boolean postgres;
    private final PostgresIndexes migrations;

    private RelationalQueries(Set<String> dialects) {
        postgres = dialects.equals(Set.of(JdbcDatabases.POSTGRES));
        migrations = new PostgresIndexes(postgres);
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        List<SqlSources.Query> queries = SqlSources.of(context);
        DbSchema schema = DbSchema.of(context);
        if (queries.isEmpty() && schema.scripts().isEmpty()) {
            return;
        }
        // Все зависимые индексы инициализируются до входа в вычисление индекса правил.
        JdbcDatabases.urls(context);
        Index index = context.indexes().module(Index.class,
                () -> new RelationalQueries(JdbcDatabases.of(context)).analyze(schema, queries));
        for (Problem problem : index.problems()) {
            if (problem.kind() == kind) {
                scan.report(problem.file(), problem.line(), problem.detail());
            }
        }
    }

    private Index analyze(DbSchema schema, List<SqlSources.Query> queries) {
        if (schema.scripts().stream().anyMatch(script -> script.file().lines().stream()
                .anyMatch(line -> INTERESTING.matcher(line).find()))) {
            schema.replayChanges(this::migration);
        }
        for (SqlSources.Query query : queries) {
            if (INTERESTING.matcher(query.text()).find() || !query.nativeSql()
                    && query.text().stripLeading().regionMatches(true, 0, "from", 0, 4)) {
                DbSchema visible = query.node().map(schema::visibleFrom).orElse(schema);
                boolean pg = SqlDialects.of(query.file()).map(SqlDialects.POSTGRES::equals).orElse(postgres);
                String text = query.text().stripLeading();
                if (!query.nativeSql() && text.regionMatches(true, 0, "from", 0, 4)) {
                    text = "select 1 " + text;
                }
                check(query.file(), query.line(), text, visible, query.nativeSql(), pg);
            }
        }
        return new Index(List.copyOf(problems));
    }

    private void migration(TextFile file, MigrationCursor cursor, SqlStatements.Statement statement,
                           DbSchema schema, List<DbSchema.Change> changes) {
        boolean pg = migrations.postgres(file, cursor);
        if (pg && migrations.invalidTransaction(statement.text())) {
            problems.add(new Problem(Kind.CONCURRENT_INDEX, file.path(), statement.line(),
                    "PostgreSQL не допускает эту операцию с CONCURRENTLY внутри транзакции. "
                            + "Выделите её в отдельную нетранзакционную миграцию."));
        }
        if (INTERESTING.matcher(statement.text()).find() && !statement.text().contains("${")) {
            check(file.path(), statement.line(), statement.text(), schema, true, pg);
        }
    }

    private void check(Path file, int line, String text, DbSchema schema, boolean nativeSql, boolean pg) {
        SelectDocument.inspect(text, schema, nativeSql, pg,
                (kind, detail) -> problems.add(new Problem(kind, file, line, detail)));
    }
}
