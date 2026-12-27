package ru.akvine.zond.rules;

import ru.akvine.zond.loaders.ResourceFiles;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Файлы вне загруженных исходников относятся к папке целиком, независимо от числа приложений в ней. */
public abstract class AbstractFolderRule extends AbstractContextRule {
    private static final Set<String> IGNORED = Set.of(
            "build", "target", "out", "node_modules", ".git", ".gradle", ".idea", ".mvn", ".settings");
    private static final int MAX_FILES = 50_000;

    @Override
    public final List<Violation> checkParts(List<ScanContext> parts) {
        Set<Path> seen = new HashSet<>();
        List<Violation> result = new ArrayList<>();
        for (ScanContext part : parts) {
            if (seen.add(part.root().toAbsolutePath().normalize())) {
                result.addAll(checkContext(part));
            }
        }
        return result;
    }

    @Override
    public final List<Violation> checkContext(ScanContext context) {
        Path root = context.root().toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<Path> files = ResourceFiles.list(root, IGNORED, file -> !IGNORED.contains(file.getFileName().toString()),
                depth(), MAX_FILES);
        return checkFolder(root, files);
    }

    protected abstract int depth();

    protected abstract List<Violation> checkFolder(Path root, List<Path> files);
}
