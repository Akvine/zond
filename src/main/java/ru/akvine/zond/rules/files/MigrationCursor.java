package ru.akvine.zond.rules.files;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;

import java.util.ArrayList;
import java.util.List;

/** Последовательный обход команд и границ changeSet без повторного поиска по всему журналу. */
public final class MigrationCursor {
    public record Boundary(int line, String condition, boolean excluded) {}

    private final List<Boundary> boundaries = new ArrayList<>();
    private final List<SqlStatements.Statement> statements;
    private final MigrationPlan.Script script;
    private int next;

    public MigrationCursor(TextFile file) {
        this(new MigrationPlan.Script(file));
    }

    public MigrationCursor(MigrationPlan.Script script) {
        this.script = script;
        TextFile file = script.file();
        List<SqlStatements.Statement> parsed;
        if (file.type() == TextFileType.SQL) {
            // Лексер отличает настоящую директиву от строки внутри функции и блочного комментария.
            boolean formatted = Liquibase.isFormattedSql(file);
            parsed = SqlStatements.parse(file.lines(), line -> {
                String directive = file.lines().get(line - 1);
                boundary(line, Liquibase.sqlCondition(directive),
                        formatted ? Liquibase.sqlFilter(directive) : LiquibaseFilters.Selection.NONE);
            });
        } else {
            for (Liquibase.ChangeSet changeSet : Liquibase.changeSets(file)) {
                boundary(changeSet.line(), changeSet.condition(), changeSet.filter());
            }
            parsed = SqlStatements.of(file);
        }
        if (script.from() == 1 && script.until() == Integer.MAX_VALUE && boundaries.stream().noneMatch(Boundary::excluded)) {
            statements = parsed;
        } else {
            statements = parsed.stream().filter(statement -> selected(statement.line())).toList();
            next = 0;
        }
    }

    public void boundary(int line, String condition, LiquibaseFilters.Selection filter) {
        String inherited = script.inheritedLabels();
        if (!inherited.isBlank()) {
            String labels = filter.labels().isBlank() ? inherited : inherited + "," + filter.labels();
            filter = new LiquibaseFilters.Selection(filter.contexts(), labels, filter.database());
        }
        boolean excluded = script.filters().excludes(filter);
        if (!boundaries.isEmpty() && boundaries.getLast().line() == line) {
            // Несколько XML-наборов на одной строке не различимы по координатам.
            excluded &= boundaries.removeLast().excluded();
        }
        boundaries.add(new Boundary(line, condition, excluded));
    }

    public boolean selected(int line) {
        if (!script.contains(line)) {
            return false;
        }
        advanceTo(line);
        return next == 0 || !boundaries.get(next - 1).excluded();
    }

    public List<SqlStatements.Statement> statements() {
        return statements;
    }

    /** Возвращает true при переходе в новый набор изменений. */
    public boolean advanceTo(int line) {
        int previous = next;
        while (next < boundaries.size() && boundaries.get(next).line() <= line) {
            next++;
        }
        return previous != next;
    }

    public String condition() {
        String condition = next == 0 ? "" : boundaries.get(next - 1).condition();
        return script.conditional() ? "include|" + condition : condition;
    }

    public int boundaryLine() {
        return next == 0 ? 0 : boundaries.get(next - 1).line();
    }
}
