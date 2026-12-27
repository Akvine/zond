package ru.akvine.zond.rules.support.binding;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.SpringVersions;
import ru.akvine.zond.rules.files.SpringVersions.Declared;
import ru.akvine.zond.rules.files.SpringVersions.Version;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Выбирает ближайшее объявление Spring Boot для файла, без подстановки версии соседнего модуля. */
public final class BootModules {
    private final Map<Path, Map<Version, Declared>> versions = new HashMap<>();

    private BootModules(ScanContext context) {
        for (SpringVersions.Declared declaration : SpringVersions.folder(context)) {
            Path folder = declaration.file().path().toAbsolutePath().normalize().getParent();
            versions.computeIfAbsent(folder, ignored -> new HashMap<>()).putIfAbsent(declaration.version(), declaration);
        }
    }

    public static BootModules of(ScanContext context) {
        return context.indexes().project(BootModules.class, () -> new BootModules(context));
    }

    public Optional<Version> version(Path file) {
        return declaration(file).map(Declared::version);
    }

    public Optional<Declared> declaration(Path file) {
        for (Path dir = file.toAbsolutePath().normalize().getParent(); dir != null; dir = dir.getParent()) {
            Map<Version, Declared> found = versions.get(dir);
            if (found != null) {
                return found.size() == 1 ? Optional.of(found.values().iterator().next()) : Optional.empty();
            }
        }
        return Optional.empty();
    }
}
