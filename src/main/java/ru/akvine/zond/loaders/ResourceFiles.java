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

    private ResourceFiles(Path root, Set<String> skippedDirectories, Predicate<Path> included) {
        this.root = root;
        this.skippedDirectories = skippedDirectories;
        this.included = included;
    }

    public static List<Path> list(Path root, Set<String> skippedDirectories, Predicate<Path> included) {
        ResourceFiles visitor = new ResourceFiles(root, skippedDirectories, included);
        try {
            Files.walkFileTree(root, visitor);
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
