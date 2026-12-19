package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Порядок выполнения и независимые истории схем. Храним диапазоны строк, без копий SQL и снимков всех таблиц. */
public record MigrationPlan(List<Script> scripts) {
    public record Script(TextFile file, Path sequence, int from, int until, LiquibaseFilters filters,
                         String inheritedLabels, boolean conditional) {
        public Script(TextFile file) {
            this(file, file.path(), 1, Integer.MAX_VALUE, LiquibaseFilters.UNKNOWN, "", false);
        }

        public boolean contains(int line) {
            return line >= from && line < until;
        }

        public List<SqlStatements.Statement> statements() {
            return new MigrationCursor(this).statements();
        }

        public Script endingBefore(int line) {
            return new Script(file, sequence, from, Math.min(line, until), filters, inheritedLabels, conditional);
        }
    }

    public MigrationPlan {
        scripts = List.copyOf(scripts);
    }

    public static MigrationPlan of(ScanContext context) {
        return context.indexes().module(MigrationPlan.class,
                () -> LiquibaseOrder.plan(DbSchema.sortedFiles(context), context.configFiles()));
    }

    /** Совпадающие версии в одном каталоге не имеют гарантированного порядка. */
    public static Set<Path> ambiguousDirectories(List<TextFile> files) {
        Map<Path, Set<FlywayVersion>> seen = new HashMap<>();
        Set<Path> ambiguous = new HashSet<>();
        for (TextFile file : files) {
            Optional<FlywayVersion> version = FlywayVersion.of(file);
            Path directory = file.path().getParent();
            if (version.isPresent() && !seen.computeIfAbsent(directory, ignored -> new HashSet<>()).add(version.get())) {
                ambiguous.add(directory);
            }
        }
        return ambiguous;
    }

    public List<TextFile> files() {
        Set<Path> seen = new HashSet<>();
        return scripts.stream().map(Script::file).filter(file -> seen.add(file.path())).toList();
    }

    /** Восстанавливаем только выбранную цепочку. Повторяемые R__ не относятся к конкретной версии V. */
    public Optional<DbSchema> atVersion(Path directory, FlywayVersion version) {
        List<Script> prefix = new ArrayList<>();
        for (Script script : scripts) {
            if (script.sequence().equals(directory)) {
                Optional<FlywayVersion> current = FlywayVersion.of(script.file());
                if (current.isPresent()) {
                    prefix.add(script);
                    if (current.get().equals(version)) {
                        return Optional.of(DbSchema.fromScripts(prefix));
                    }
                }
            }
        }
        return Optional.empty();
    }

    /** Точный срез журнала после changeSet, включая содержимое ранее обработанных include. */
    public Optional<DbSchema> afterChangeSet(Path file, String author, String id) {
        for (int index = 0; index < scripts.size(); index++) {
            Script script = scripts.get(index);
            if (!file.equals(script.file().path())) {
                continue;
            }
            List<Liquibase.ChangeSet> changes = Liquibase.changeSets(script.file());
            for (int position = 0; position < changes.size(); position++) {
                Liquibase.ChangeSet change = changes.get(position);
                if (change.author().equals(author) && change.id().equals(id) && script.contains(change.line())) {
                    List<Script> prefix = new ArrayList<>();
                    for (int earlier = 0; earlier < index; earlier++) {
                        Script part = scripts.get(earlier);
                        if (part.sequence().equals(script.sequence())) {
                            prefix.add(part);
                        }
                    }
                    int next = position + 1 == changes.size() ? script.until() : changes.get(position + 1).line();
                    prefix.add(script.endingBefore(next));
                    return Optional.of(DbSchema.fromScripts(prefix));
                }
            }
        }
        return Optional.empty();
    }
}
