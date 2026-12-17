package ru.akvine.zond.loaders;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** Одинаковый порядок папок в обоих меню, в том числе для имён, различающихся только регистром. */
public final class ProjectDirectories {
    private static final Comparator<Path> BY_NAME = Comparator
            .comparing((Path path) -> path.getFileName().toString(), String.CASE_INSENSITIVE_ORDER)
            .thenComparing(Path::getFileName);

    private ProjectDirectories() {
    }

    public static List<Path> list(Path directory) throws IOException {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.filter(entry -> !entry.getFileName().toString().startsWith("."))
                    .filter(Files::isDirectory)
                    .sorted(BY_NAME)
                    .toList();
        }
    }
}
