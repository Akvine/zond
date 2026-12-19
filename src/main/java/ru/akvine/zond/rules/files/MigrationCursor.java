package ru.akvine.zond.rules.files;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;

import java.util.ArrayList;
import java.util.List;

/** Последовательный обход команд и границ changeSet без повторного поиска по всему журналу. */
public final class MigrationCursor {
    public record Boundary(int line, String condition) {
    }

    private final List<Boundary> boundaries = new ArrayList<>();
    private final List<SqlStatements.Statement> statements;
    private int next;

    public MigrationCursor(TextFile file) {
        if (file.type() == TextFileType.SQL) {
            // Лексер отличает настоящую директиву от строки внутри функции и блочного комментария.
            statements = SqlStatements.parse(file.lines(), line ->
                    boundaries.add(new Boundary(line, Liquibase.sqlCondition(file.lines().get(line - 1)))));
        } else {
            for (Liquibase.ChangeSet changeSet : Liquibase.changeSets(file)) {
                String condition = changeSet.condition();
                boolean conditional = condition.chars().anyMatch(symbol -> symbol != '|');
                boundaries.add(new Boundary(changeSet.line(), conditional ? condition : ""));
            }
            statements = SqlStatements.of(file);
        }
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
        return next == 0 ? "" : boundaries.get(next - 1).condition();
    }

    public int boundaryLine() {
        return next == 0 ? 0 : boundaries.get(next - 1).line();
    }
}
