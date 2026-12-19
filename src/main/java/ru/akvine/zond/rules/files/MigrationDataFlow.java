package ru.akvine.zond.rules.files;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.support.SqlLexer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Состояние данных перед командой. Между независимыми changeSet приложение могло записать строки. */
public final class MigrationDataFlow {
    private static final String NAME = "(\\w+(?:\\.\\w+)*)";
    private static final Pattern TARGET = Pattern.compile(
            "(?i)^(?:alter table|drop table(?: if exists)?|truncate(?: table)?|update|delete from|insert into) "
                    + NAME + "(?= |\\(|$)");
    private static final Pattern CREATE = Pattern.compile("(?i)^create table " + NAME + "\\s*\\(");
    private static final Pattern EMPTY = Pattern.compile("(?i)^(?:delete from|truncate(?: table)?) " + NAME + "$");
    private static final Pattern INSERT = Pattern.compile("(?i)^insert into " + NAME + "(?= |\\(|$)");
    private static final Pattern SET_REQUIRED = Pattern.compile(
            "(?i)^alter table " + NAME + " alter (?:column )?(\\w+) set not null$");
    private static final Pattern DROP_FIELD = Pattern.compile(
            "(?i)^alter table " + NAME + " drop column (?:if exists )?(\\w+)$");
    private static final Pattern UPDATE = Pattern.compile("(?i)^update " + NAME + " set (.+)$");
    private static final Pattern ASSIGNMENT = Pattern.compile("(?i)^(\\w+)\\s*=");
    private static final Pattern TABLE_ADD = Pattern.compile("(?i)^alter table " + NAME + " add ");
    private static final Pattern OPTIONAL_ADD = Pattern.compile("(?i)\\bif not exists\\b");
    private static final Pattern INITIALIZED = Pattern.compile(
            "(?i)\\b(?:default(?!\\s*\\(*\\s*null\\b)|generated|auto_increment|identity|serial|smallserial|bigserial|not null)\\b");
    private static final Pattern SAFE_DDL = Pattern.compile("(?i)^(?:create (?:unique )?index|drop index|"
            + "create sequence|drop sequence|alter table \\S+ (?:add|drop) constraint)\\b");
    private static final Pattern CREATE_AS = Pattern.compile("(?i)\\b(?:select|as table|as values|partition of)\\b");

    private static final Pattern RELEVANT = Pattern.compile("(?i)^(?:alter table|drop table|truncate|update|delete|with)\\b");
    private static final Pattern LOOK_AHEAD = Pattern.compile("(?i)^(?:drop table|truncate|delete from)\\b");
    private static final Pattern CREATE_NEXT = Pattern.compile("(?i)^create table\\b");

    public record Step(SqlStatements.Statement statement, boolean empty, boolean backfill, boolean firstInBatch,
                       String missingFill, MigrationRows.Origin added, MigrationRows.Origin insertion) {
        public String evidence() {
            String origin = added == null ? "" : " Добавление колонки — " + added.location() + ".";
            String seed = insertion == null ? "" : " Предыдущая вставка в таблицу — " + insertion.location()
                    + ". Проверьте, остались ли эти строки.";
            return origin + seed;
        }
    }

    public record Migration(Path file, List<Step> steps, boolean setupScript) {
        public boolean hasNext(int index) {
            return index + 1 < steps.size() && !steps.get(index + 1).firstInBatch();
        }

        public boolean reloaded(int index) {
            if (!hasNext(index)) {
                return false;
            }
            Matcher target = TARGET.matcher(steps.get(index).statement().text());
            Matcher insert = INSERT.matcher(steps.get(index + 1).statement().text());
            return target.find() && insert.find() && name(target).equals(name(insert));
        }
    }

    public record Index(List<Migration> migrations) {
    }

    private static final Set<String> DATABASES = Set.of("postgresql", "mysql", "oracle", "mariadb", "mssql",
            "h2", "hsqldb", "db2");
    private final ContextualBackfill contextual = new ContextualBackfill();
    private final Set<String> empty = new HashSet<>();
    private final Set<String> newlyCreated = new HashSet<>();
    private final Map<String, Set<String>> fresh = new HashMap<>();
    private final Path file;
    private final MigrationRows history;
    private final MigrationGuards guards;
    private final MigrationCursor cursor;
    private int previous;

    public MigrationDataFlow(TextFile file) {
        this(new MigrationPlan.Script(file), new MigrationRows());
    }

    public MigrationDataFlow(MigrationPlan.Script script, MigrationRows history) {
        this.history = history;
        file = script.file().path();
        guards = new MigrationGuards(script.file());
        cursor = new MigrationCursor(script);
        previous = script.from() - 1;
    }

    public static List<Migration> of(ScanContext context) {
        MigrationPlan plan = MigrationPlan.of(context);
        return context.indexes().module(Index.class, () -> analyze(plan)).migrations();
    }

    public static Index analyze(MigrationPlan plan) {
        Map<Path, MigrationRows> histories = new HashMap<>();
        List<Migration> result = new ArrayList<>();
        for (MigrationPlan.Script script : plan.scripts()) {
            MigrationRows rows = histories.computeIfAbsent(script.sequence(), ignored -> new MigrationRows());
            MigrationDataFlow flow = new MigrationDataFlow(script, rows);
            List<Step> steps = flow.analyze();
            // Например, sqlFile или loadData в конце набора может менять уже известные данные.
            if (flow.guards.invalidated(flow.previous + 1, script.until() - 1)) {
                rows.reset();
            }
            if (!steps.isEmpty()) {
                result.add(new Migration(script.file().path(), steps, setupScript(script.file())));
            }
        }
        return new Index(List.copyOf(result));
    }

    public static boolean setupScript(TextFile file) {
        return file.type() == TextFileType.SQL && !Liquibase.isFormattedSql(file)
                && FlywayVersion.of(file).isEmpty() && !file.name().startsWith("R__")
                && !FlywayVersion.inMigrationDirectory(file.path());
    }

    public List<Step> analyze() {
        List<SqlStatements.Statement> statements = cursor.statements();
        List<Step> result = new ArrayList<>();
        boolean neighbor = false;
        for (SqlStatements.Statement statement : statements) {
            Step step = visit(statement);
            String sql = statement.text();
            if (RELEVANT.matcher(sql).find() || neighbor && CREATE_NEXT.matcher(sql).find()) {
                result.add(step);
            } else if (neighbor) {
                // Для распознавания перезагрузки нужна только таблица первой INSERT.
                // Не удерживаем в индексе содержимое справочников и остальных INSERT.
                Matcher insert = INSERT.matcher(sql);
                if (insert.find()) {
                    SqlStatements.Statement header = new SqlStatements.Statement(insert.group(), statement.line());
                    result.add(new Step(header, false, false, step.firstInBatch(), "", null, null));
                }
            }
            neighbor = LOOK_AHEAD.matcher(sql).find();
            previous = statement.line();
        }
        return List.copyOf(result);
    }

    public Step visit(SqlStatements.Statement statement) {
        int line = statement.line();
        String sql = statement.text();
        boolean boundary = cursor.advanceTo(line);
        if (boundary) {
            clearBatch();
        }
        boolean uncertain = guards.invalidated(previous, line);
        if (uncertain) {
            forget();
        }
        if (boundary && !uncertain) {
            int start = cursor.boundaryLine();
            guards.readFormatted(start, line);
            empty.addAll(guards.emptyTables(start));
            guards.filledColumns(start).forEach(history::filled);
        }
        Matcher target = TARGET.matcher(sql);
        String table = target.find() ? name(target) : "";
        boolean perDatabaseSetup = DATABASES.contains(cursor.condition()) && newlyCreated.contains(table)
                && TABLE_ADD.matcher(sql).find();
        boolean noRows = empty.contains(table) || perDatabaseSetup;
        Matcher required = SET_REQUIRED.matcher(sql);
        String missing = required.matches() && !guards.explicitFill(line) ? required.group(2) : "";
        MigrationRows.Origin added = missing.isEmpty() ? null : history.missing(table, missing, cursor.condition());
        MigrationRows.Origin insertion = history.inserted(table);
        boolean initialization = !uncertain && contextual.accept(sql, cursor.condition(), boundary);
        boolean backfill = initialization || backfill(sql, table);
        if (!uncertain) {
            apply(sql, table, line, noRows);
        }
        return new Step(statement, noRows, backfill, boundary || uncertain, added == null ? "" : missing,
                added, insertion);
    }

    public void clearBatch() {
        fresh.clear();
        empty.clear();
    }

    public void forget() {
        clearBatch();
        newlyCreated.clear();
        history.reset();
        contextual.reset();
    }

    public void apply(String sql, String table, int line, boolean noRows) {
        Matcher create = CREATE.matcher(sql);
        if (create.find()) {
            String name = name(create);
            invalidate(name);
            history.remove(name);
            if (!guards.conditional(previous, line) && !CREATE_AS.matcher(SqlLexer.mask(sql)).find()) {
                empty.add(name);
                if (cursor.condition().isEmpty()) {
                    newlyCreated.add(name);
                }
            }
            return;
        }
        if (SAFE_DDL.matcher(sql).find()) {
            return;
        }
        if (table.isEmpty()) {
            // Включая смену схемы, вызов процедуры или SQL, который мог заполнить новую колонку.
            forget();
            return;
        }
        if (TABLE_ADD.matcher(sql).find() && !OPTIONAL_ADD.matcher(sql).find()) {
            for (DbSchema.AddedColumn column : DbSchema.addedColumns(sql)) {
                String name = column.column().toLowerCase(Locale.ROOT);
                fresh.computeIfAbsent(table, ignored -> new HashSet<>()).add(name);
                if (!noRows && !INITIALIZED.matcher(column.definition()).find()) {
                    history.add(table, name, new MigrationRows.Origin(file, line, cursor.condition()));
                } else {
                    history.remove(table, name);
                }
            }
            return;
        }
        Matcher drop = DROP_FIELD.matcher(sql);
        if (drop.matches()) {
            String removed = drop.group(2).toLowerCase(Locale.ROOT);
            if (fresh.containsKey(table)) {
                fresh.get(table).remove(removed);
            }
            history.remove(table, removed);
            return;
        }
        Matcher required = SET_REQUIRED.matcher(sql);
        if (required.matches()) {
            history.remove(table, required.group(2));
            return;
        }
        history.write(sql, table, new MigrationRows.Origin(file, line, cursor.condition()));
        invalidate(table);
        if (EMPTY.matcher(sql).matches()) {
            empty.add(table);
        }
    }

    public void invalidate(String table) {
        empty.remove(table);
        newlyCreated.remove(table);
        fresh.remove(table);
    }

    /** Только первое заполнение новых полей в текущей миграции. Не смешиваем схемы с одинаковыми именами. */
    public boolean backfill(String sql, String table) {
        Set<String> added = fresh.get(table);
        if (added == null) {
            return false;
        }
        Matcher update = UPDATE.matcher(sql);
        if (!update.matches()) {
            return false;
        }
        List<String> assignments = DbSchema.splitTopLevel(SqlLexer.maskLiterals(update.group(2)));
        for (String part : assignments) {
            Matcher column = ASSIGNMENT.matcher(part.stripLeading());
            if (!column.find() || !added.contains(column.group(1).toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return !assignments.isEmpty();
    }

    public static String name(Matcher match) {
        return match.group(1).toLowerCase(Locale.ROOT);
    }
}
