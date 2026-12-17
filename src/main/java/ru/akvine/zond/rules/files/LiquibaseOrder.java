package ru.akvine.zond.rules.files;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.parsers.XmlParser;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlParser;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Порядок файлов, явно подключённых в мастер-журналах Liquibase. Читаем только уже загруженные пути проекта. */
public final class LiquibaseOrder {
    private static final String RELATIVE = "relativeToChangelogFile";
    private final Map<Path, TextFile> files = new HashMap<>();
    private final Map<Path, List<TextFile>> children = new HashMap<>();
    private final Set<Path> referenced = new HashSet<>();

    public static List<TextFile> order(List<TextFile> migrations) {
        List<TextFile> masters = migrations.stream()
                .filter(file -> file.type() == TextFileType.LIQUIBASE_XML || file.type() == TextFileType.LIQUIBASE_YAML)
                .filter(file -> file.lines().stream().anyMatch(line -> line.contains("include")))
                .toList();
        if (masters.isEmpty()) {
            return migrations;
        }
        LiquibaseOrder order = new LiquibaseOrder();
        for (TextFile file : migrations) {
            order.files.put(file.path().toAbsolutePath().normalize(), file);
        }
        masters.forEach(order::readIncludes);
        return order.visit(migrations);
    }

    public void readIncludes(TextFile master) {
        List<TextFile> includes = new ArrayList<>();
        if (master.type() == TextFileType.LIQUIBASE_XML) {
            XmlParser.parse(master.lines()).ifPresent(root -> {
                for (XmlElement child : root.children()) {
                    if (child.name().equals("include") || child.name().equals("includeAll")) {
                        boolean all = child.name().equals("includeAll");
                        include(master, child.attribute(all ? "path" : "file"), all,
                                Boolean.parseBoolean(child.attribute(RELATIVE)), includes);
                    }
                }
            });
        } else {
            for (YamlNode document : YamlParser.parse(master.lines()).orElse(List.of())) {
                for (YamlNode item : document.get("databaseChangeLog").items()) {
                    boolean all = item.get("includeAll").exists();
                    YamlNode child = item.get(all ? "includeAll" : "include");
                    if (child.exists()) {
                        include(master, child.get(all ? "path" : "file").text(), all,
                                Boolean.parseBoolean(child.get(RELATIVE).text()), includes);
                    }
                }
            }
        }
        if (!includes.isEmpty()) {
            children.put(master.path(), includes);
            includes.forEach(file -> referenced.add(file.path()));
        }
    }

    public void include(TextFile master, String raw, boolean directory, boolean relative, List<TextFile> includes) {
        String path = raw.strip().replaceFirst("^classpath:/*", "");
        if (path.isEmpty() || path.contains("$")) {
            return;
        }
        try {
            Path base = master.path().toAbsolutePath().getParent();
            while (base != null) {
                Path target = base.resolve(path).normalize();
                if (directory) {
                    List<TextFile> group = files.entrySet().stream()
                            .filter(entry -> entry.getKey().startsWith(target) && entry.getValue() != master)
                            .map(Map.Entry::getValue)
                            .sorted(Comparator.comparing(TextFile::path))
                            .toList();
                    if (!group.isEmpty()) {
                        includes.addAll(group);
                        return;
                    }
                } else if (files.containsKey(target)) {
                    includes.add(files.get(target));
                    return;
                }
                // Путь без relativeToChangelogFile ищется от корня ресурсов этого модуля.
                if (relative || base.getFileName() == null || base.getFileName().toString().equals("resources")) {
                    return;
                }
                base = base.getParent();
            }
        } catch (InvalidPathException invalidPath) {
            // Виртуальный путь нестандартного загрузчика Liquibase нельзя сопоставить с локальным файлом.
        }
    }

    public List<TextFile> visit(List<TextFile> migrations) {
        Set<Path> visited = new HashSet<>();
        List<TextFile> ordered = new ArrayList<>(migrations.size());
        for (TextFile file : migrations) {
            if (!referenced.contains(file.path())) {
                append(file, visited, ordered);
            }
        }
        // Цикл в подключениях не должен приводить к потере файлов или рекурсии.
        for (TextFile file : migrations) {
            if (!visited.contains(file.path())) {
                append(file, visited, ordered);
            }
        }
        return List.copyOf(ordered);
    }

    public void append(TextFile root, Set<Path> visited, List<TextFile> ordered) {
        Deque<TextFile> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            TextFile file = stack.pop();
            if (visited.add(file.path())) {
                ordered.add(file);
                for (TextFile child : children.getOrDefault(file.path(), List.of()).reversed()) {
                    stack.push(child);
                }
            }
        }
    }
}
