package ru.akvine.zond.rules.files;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import ru.akvine.zond.loaders.GitCommand;
import ru.akvine.zond.loaders.GitComparison;
import ru.akvine.zond.loaders.GitSnapshot;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.rules.support.Modules;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** Старые клиенты БД в точке ответвления. Для обычного запуска локальная история не читается. */
public final class MigrationBaseline {
    private static final int MAX_FILES = 256;
    private static final long MAX_BYTES = 512 * 1024;
    private static final MigrationBaseline EMPTY = new MigrationBaseline(null, Map::of);

    private final ScanOptions options;
    private final Supplier<Map<MigrationConsumers.Column, List<MigrationConsumers.Use>>> load;
    private Map<MigrationConsumers.Column, List<MigrationConsumers.Use>> index;

    public MigrationBaseline(ScanOptions options,
                             Supplier<Map<MigrationConsumers.Column, List<MigrationConsumers.Use>>> load) {
        this.options = options;
        this.load = load;
    }

    /** Чтение происходит только по запросу активного правила и только для изменённой миграции. */
    public static void attach(ScanContext context, Path repository, GitComparison range, ScanOptions options) {
        context.indexes().project(MigrationBaseline.class, () -> new MigrationBaseline(options,
                () -> collect(repository, context.root(), range, options)));
    }

    public static MigrationBaseline of(ScanContext context) {
        return context.indexes().project(MigrationBaseline.class, () -> EMPTY);
    }

    public synchronized Optional<String> find(Path migration, MigrationConsumers.Column column, Modules modules) {
        if (options == null || !options.isChanged(migration)) {
            return Optional.empty();
        }
        if (index == null) {
            index = load.get();
        }
        return index.getOrDefault(column, List.of()).stream()
                .filter(use -> !modules.areSeparate(migration, use.file()))
                .map(MigrationConsumers.Use::description).findFirst();
    }

    public static Map<MigrationConsumers.Column, List<MigrationConsumers.Use>> collect(
            Path directory, Path root, GitComparison range, ScanOptions options) {
        String names = GitCommand.run(directory, "diff", "--no-ext-diff", "--no-textconv", "--no-renames",
                "--relative", "--name-only", "-z", "--diff-filter=MDT", range.ancestor(), range.commit(),
                "--", "*.java").orElse("");
        Set<String> selected = new HashSet<>();
        for (String name : names.split("\0")) {
            if (name.endsWith(".java")) {
                selected.add(name);
            }
        }
        if (selected.isEmpty()) {
            return Map.of();
        }
        Map<MigrationConsumers.Column, List<MigrationConsumers.Use>> result = new HashMap<>();
        JavaParser parser = new JavaParser(new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21).setStoreTokens(false));
        // Файлы текущей рабочей копии не участвуют. GitSnapshot отбрасывает ссылки и проверяет каждый путь.
        List<Path> paths = new ArrayList<>();
        try (GitSnapshot previous = GitSnapshot.open(directory, range.ancestor(), path -> {
            if (paths.size() >= MAX_FILES || !selected.contains(path.toString().replace('\\', '/'))
                    || TestPaths.isTest(path) || !options.includes(root, root.resolve(path))) {
                return false;
            }
            paths.add(path);
            return true;
        })) {
            for (Path path : paths) {
                Path file = previous.root().resolve(path);
                if (Files.size(file) <= MAX_BYTES) {
                    ParseResult<CompilationUnit> parsed = parser.parse(file);
                    if (parsed.isSuccessful() && parsed.getResult().isPresent()) {
                        SourceFile source = new SourceFile(root.resolve(path), parsed.getResult().get());
                        ScanContext single = new ScanContext(root, List.of(source), List.of(), List.of());
                        new MigrationConsumers(single).export(result);
                    }
                }
            }
        } catch (IOException | UncheckedIOException unavailable) {
            // Отсутствие среза означает отсутствие дополнительных доказательств, предупреждение сохраняется.
            return Map.of();
        }
        return result;
    }
}
