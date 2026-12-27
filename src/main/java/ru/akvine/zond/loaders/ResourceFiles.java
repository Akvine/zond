package ru.akvine.zond.loaders;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Собирает ресурсы в порядке путей, не заходя в исключённые каталоги сборки. */
public final class ResourceFiles extends SimpleFileVisitor<Path> {
    private final Path root;
    private final Set<String> skippedDirectories;
    private final Predicate<Path> included;
    private final List<Path> files = new ArrayList<>();
    private final int limit;

    private ResourceFiles(Path root, Set<String> skippedDirectories, Predicate<Path> included, int limit) {
        this.root = root;
        this.skippedDirectories = skippedDirectories;
        this.included = included;
        this.limit = limit;
    }

    public static List<Path> list(Path root, Set<String> skippedDirectories, Predicate<Path> included) {
        return list(root, skippedDirectories, included, Integer.MAX_VALUE, Integer.MAX_VALUE);
    }

    public static List<Path> list(Path root, Set<String> skippedDirectories, Predicate<Path> included,
                                  int depth, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        ResourceFiles visitor = new ResourceFiles(root, skippedDirectories, included, limit);
        try {
            Files.walkFileTree(root, Set.of(), depth, visitor);
        } catch (IOException failure) {
            System.err.println("Не удалось обойти " + root + ": " + failure.getMessage());
        }
        visitor.files.sort(Path::compareTo);
        return visitor.files;
    }

    @Override
    public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
        // Путь до корня сканирования сам может содержать build или target.
        if (!directory.equals(root) && skippedDirectories.contains(directory.getFileName().toString())) {
            return FileVisitResult.SKIP_SUBTREE;
        }
        return FileVisitResult.CONTINUE;
    }

    @Override
    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
        boolean regular = attributes.isRegularFile() || attributes.isSymbolicLink() && Files.isRegularFile(file);
        if (regular && included.test(file)) {
            files.add(file);
            if (files.size() >= limit) {
                return FileVisitResult.TERMINATE;
            }
        }
        return FileVisitResult.CONTINUE;
    }

    @Override
    public FileVisitResult visitFileFailed(Path file, IOException failure) {
        return FileVisitResult.CONTINUE;
    }

    @Override
    public FileVisitResult postVisitDirectory(Path directory, IOException failure) {
        return FileVisitResult.CONTINUE;
    }
}
