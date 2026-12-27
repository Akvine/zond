package ru.akvine.zond.loaders;

import ru.akvine.zond.models.ScanOptions;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** Отсекает служебные поддеревья до чтения файлов. В build могут находиться нужные генерируемые классы. */
public final class JavaSourceFiles extends SimpleFileVisitor<Path> {
    private final Path root;
    private final Predicate<Path> included;
    private final List<Path> files = new ArrayList<>();

    private JavaSourceFiles(Path root, Predicate<Path> included) {
        this.root = root;
        this.included = included;
    }

    public static List<Path> find(Path root, Predicate<Path> included) {
        JavaSourceFiles visitor = new JavaSourceFiles(root, included);
        try {
            Files.walkFileTree(root, visitor);
        } catch (IOException failure) {
            throw new UncheckedIOException("Не удалось прочитать Java-файлы в " + root, failure);
        }
        visitor.files.sort(Path::compareTo);
        return List.copyOf(visitor.files);
    }

    @Override
    public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
        if (!directory.equals(root) && ScanOptions.servicePath(root.relativize(directory))) {
            return FileVisitResult.SKIP_SUBTREE;
        }
        return FileVisitResult.CONTINUE;
    }

    @Override
    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
        if (file.getFileName().toString().endsWith(".java")
                && (attributes.isRegularFile() || attributes.isSymbolicLink() && Files.isRegularFile(file))
                && included.test(file)) {
            files.add(file);
        }
        return FileVisitResult.CONTINUE;
    }
}
