package ru.akvine.zond.rules.support;

import lombok.experimental.UtilityClass;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.loaders.GitCommand;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * История миграций в git. Миграцию, которая давно лежит в репозитории, уже применили и переписывать не будут:
 * замечание к ней - справка о том, что было сделано, а не задача. Задача - миграция, которую меняли недавно
 * или еще не закоммитили.
 */
@UtilityClass
public class MigrationHistory {
    private static final String HEAD = "HEAD";
    // Сколько дней после последнего изменения миграция считается новой
    private static final int RECENT_DAYS = 30;
    private static final String NAMES_SEPARATOR = "[\\u0000\\n]";
    private static final String SETTLED_NOTE = ". Файл миграции не менялся в git больше " + RECENT_DAYS
            + " дней - похоже, она уже применена, и это справка, а не задача";

    /** Только файлы, для которых Git подтвердил отсутствие недавних и локальных изменений. */
    public record History(Set<Path> settled) {
        private static final History UNKNOWN = new History(Set.of());

        public History {
            settled = Set.copyOf(settled);
        }
    }

    /**
     * Понижает до INFO находки в миграциях, которые давно не менялись. Если истории нет, находки остаются как есть
     */
    public List<Violation> soften(Path root, List<Violation> violations) {
        return violations.isEmpty() ? violations : soften(readHistory(root), violations);
    }

    public List<Violation> soften(ScanContext context, List<Violation> violations) {
        if (violations.isEmpty()) {
            return violations;
        }
        History history = context.indexes().project(History.class, () -> readHistory(context.root()));
        return soften(history, violations);
    }

    public List<Violation> soften(History history, List<Violation> violations) {
        if (history.settled().isEmpty()) {
            return violations;
        }
        List<Violation> result = new ArrayList<>(violations.size());
        for (Violation violation : violations) {
            boolean settled = history.settled().contains(real(violation.file()));
            result.add(settled
                    ? new Violation(ErrorLevel.INFO, violation.errorType(), violation.ruleCode(), violation.ruleName(),
                    violation.file(), violation.line(), violation.message() + SETTLED_NOTE, violation.confidence(),
                    violation.steps(), violation.evidence())
                    : violation);
        }
        return result;
    }

    public History readHistory(Path root) {
        Path directory = Files.isDirectory(root) ? root : root.toAbsolutePath().getParent();
        String top = GitCommand.run(directory, "rev-parse", "--show-toplevel").map(String::trim).orElse("");
        if (top.isEmpty()) {
            return History.UNKNOWN;
        }
        String tracked = migrationFiles(directory, "ls-files", "--cached", "--full-name");
        if (tracked == null || tracked.isEmpty()) {
            return History.UNKNOWN;
        }
        String recent = migrationFiles(directory, "log", "--since=" + RECENT_DAYS + ".days.ago",
                "--name-only", "--no-relative", "--no-renames", "--pretty=format:");
        String changed = migrationFiles(directory, "diff", "--name-only", "--no-relative", "--no-renames", HEAD);
        if (recent == null || changed == null) {
            return History.UNKNOWN;
        }

        // Неотслеживаемые и игнорируемые файлы не могут считаться давно применёнными.
        Path repository = real(Path.of(top));
        Set<Path> settled = new HashSet<>();
        collect(repository, tracked, settled::add);
        collect(repository, recent, settled::remove);
        collect(repository, changed, settled::remove);
        return new History(settled);
    }

    public String migrationFiles(Path directory, String... arguments) {
        List<String> command = new ArrayList<>(Arrays.asList(arguments));
        command.addAll(List.of("-z", "--", ":(icase)*.sql", ":(icase)*.xml", ":(icase)*.yml", ":(icase)*.yaml"));
        return GitCommand.run(directory, command.toArray(String[]::new)).orElse(null);
    }

    public void collect(Path repository, String names, Consumer<Path> accept) {
        for (String name : names.split(NAMES_SEPARATOR)) {
            if (!name.isEmpty()) {
                try {
                    accept.accept(repository.resolve(name).normalize());
                } catch (InvalidPathException exception) {
                    // Файл с недопустимым для этой системы именем сканер не мог открыть.
                }
            }
        }
    }

    // Путь, каким его видит файловая система: git и сканер могут назвать одну папку по-разному - через ссылку,
    // в другом регистре или коротким именем Windows
    private Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException exception) {
            return path.toAbsolutePath().normalize();
        }
    }
}
