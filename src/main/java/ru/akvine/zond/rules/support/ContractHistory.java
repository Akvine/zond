package ru.akvine.zond.rules.support;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.loaders.GitComparison;
import ru.akvine.zond.loaders.GitSnapshot;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.TextFile;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/** Базовые версии выбранных контрактов. Снимок Git открывается при первом запросе внутри сканирования. */
public final class ContractHistory<T> {
    private final Supplier<Map<Path, T>> reader;
    private Map<Path, T> previous;

    public ContractHistory(Supplier<Map<Path, T>> reader) {
        this.reader = reader;
    }

    public synchronized Optional<T> before(Path file) {
        if (previous == null) {
            previous = Map.copyOf(reader.get());
        }
        return Optional.ofNullable(previous.get(file));
    }

    public static <T> Optional<ContractHistory<T>> changed(ScanContext context, Path repository,
                                                            GitComparison range, ScanOptions options,
                                                            TextFileType type, Function<TextFile, Optional<T>> parser) {
        Path input = context.root().toAbsolutePath().normalize();
        Path root = Files.isRegularFile(input) ? input.getParent() : input;
        if (root == null) {
            return Optional.empty();
        }
        Set<Path> paths = new HashSet<>();
        for (TextFile file : context.textFiles()) {
            if (file.type() == type && options.isChanged(file.path()) && file.path().startsWith(root)) {
                Path relative = root.relativize(file.path());
                if (range.files().contains(relative)) {
                    paths.add(relative);
                }
            }
        }
        if (paths.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new ContractHistory<>(() -> read(repository, root, range.ancestor(), paths, type, parser)));
    }

    private static <T> Map<Path, T> read(Path repository, Path root, String ancestor, Set<Path> selected,
                                         TextFileType type, Function<TextFile, Optional<T>> parser) {
        Map<Path, T> documents = new HashMap<>();
        FileSystemTextFileLoader loader = new FileSystemTextFileLoader();
        try (GitSnapshot snapshot = GitSnapshot.open(repository, ancestor, selected::contains)) {
            for (Path relative : selected) {
                Path previous = snapshot.root().resolve(relative);
                if (Files.isRegularFile(previous)) {
                    loader.read(previous).filter(file -> file.type() == type).flatMap(parser)
                            .ifPresent(document -> documents.put(root.resolve(relative), document));
                }
            }
        } catch (UncheckedIOException unavailable) {
            return Map.of();
        }
        return documents;
    }
}
