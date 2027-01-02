package ru.akvine.zond.loaders;

import ru.akvine.zond.models.ModuleClasspath;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Готовый classpath Maven dependency:build-classpath или Gradle FileCollection.asPath.
 * Скрипты сборки не выполняются. Пути библиотек отсчитываются от файла, корни модулей — от проекта.
 */
public final class BuildClasspath {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int MAX_ENTRIES = 50_000;

    public record Export(ModuleClasspath modules, int entries, List<String> missing) {}

    public static final class Section {
        private final Set<Path> entries = new LinkedHashSet<>();
        private final Set<Path> sources = new LinkedHashSet<>();
        private final Set<String> missing = new LinkedHashSet<>();

        public Section() {
        }

        public ModuleClasspath.Scope freeze() {
            return new ModuleClasspath.Scope(List.copyOf(entries), List.copyOf(sources), Set.of(), true, missing);
        }
    }

    private BuildClasspath() {
    }

    public static Export read(Path target, Path file) {
        Path input = file.toAbsolutePath().normalize();
        Path root = target.toAbsolutePath().normalize();
        if (Files.isRegularFile(root)) {
            root = root.getParent();
        }
        Map<Path, Section> sections = new LinkedHashMap<>();
        Path current = root;
        Set<String> missing = new LinkedHashSet<>();
        int count = 0;
        int lineNumber = 0;
        for (String raw : text(input).split("\\R")) {
            lineNumber++;
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("@module ") || line.startsWith("@test ")) {
                boolean test = line.startsWith("@test ");
                Path module = directory(root, line.substring(line.indexOf(' ') + 1));
                current = test ? module.resolve("src/test") : module;
                Section section = sections.computeIfAbsent(current, unused -> new Section());
                if (test) {
                    section.sources.add(module);
                }
                continue;
            }
            Section section = sections.computeIfAbsent(current, unused -> new Section());
            if (line.startsWith("@source ")) {
                section.sources.add(directory(root, line.substring("@source ".length())));
                continue;
            }
            if (line.startsWith("@")) {
                throw new IllegalArgumentException("Неизвестная секция classpath в " + input + ", строка " + lineNumber);
            }
            for (String part : entries(line)) {
                if (++count > MAX_ENTRIES) {
                    throw new IllegalArgumentException("Слишком много элементов classpath в " + input);
                }
                Path library = input.getParent().resolve(part).normalize();
                if (Files.isRegularFile(library) && library.getFileName().toString().toLowerCase(java.util.Locale.ROOT)
                        .endsWith(".jar") || Files.isDirectory(library)) {
                    section.entries.add(library);
                } else {
                    section.missing.add(library.toString());
                    missing.add(library.toString());
                }
            }
        }
        if (sections.isEmpty()) {
            throw new IllegalArgumentException("Не найден classpath сборки в " + input);
        }
        Map<Path, ModuleClasspath.Scope> scopes = new LinkedHashMap<>();
        Set<Path> all = new LinkedHashSet<>();
        for (Map.Entry<Path, Section> pair : sections.entrySet()) {
            Section section = pair.getValue();
            for (Path dependency : section.sources) {
                if (!sections.containsKey(dependency)) {
                    throw new IllegalArgumentException("Для модуля " + dependency + " отсутствует секция @module");
                }
            }
            scopes.put(pair.getKey(), section.freeze());
            all.addAll(section.entries);
        }
        return new Export(new ModuleClasspath(scopes), all.size(), List.copyOf(missing));
    }

    public static List<String> entries(String line) {
        List<String> parts = new ArrayList<>();
        boolean windows = line.indexOf(';') >= 0 || line.matches("^\"?[a-zA-Z]:[\\\\/].*");
        for (String item : line.split(windows ? ";" : ":")) {
            String name = stripQuotes(item.strip());
            if (!name.isEmpty()) {
                parts.add(name);
            }
        }
        return List.copyOf(parts);
    }

    private static String stripQuotes(String name) {
        if (name.length() >= 2 && name.startsWith("\"") && name.endsWith("\"")) {
            return name.substring(1, name.length() - 1);
        }
        return name;
    }

    private static Path directory(Path root, String value) {
        Path path = root.resolve(stripQuotes(value.strip())).normalize();
        if (!path.startsWith(root) || !Files.isDirectory(path)) {
            throw new IllegalArgumentException("Нет каталога модуля в проверяемом проекте " + path);
        }
        return path;
    }

    private static String text(Path path) {
        try (InputStream input = Files.newInputStream(path)) {
            byte[] data = input.readNBytes(MAX_BYTES + 1);
            if (data.length > MAX_BYTES) {
                throw new IllegalArgumentException("Слишком большой файл classpath " + path);
            }
            String text = new String(data, StandardCharsets.UTF_8);
            return text.startsWith("\ufeff") ? text.substring(1) : text;
        } catch (IOException failure) {
            throw new UncheckedIOException("Не удалось прочитать classpath сборки " + path, failure);
        }
    }
}
