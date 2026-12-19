package ru.akvine.zond.rules.files;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ConfigFile;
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
    public record Include(int line, TextFile file, LiquibaseFilters.Selection filter) {}
    public record Task(TextFile file, int from, int until, String labels, boolean conditional, boolean expand) {}

    private final Map<Path, List<Include>> children = new HashMap<>();
    private final Set<Path> referenced = new HashSet<>();

    public static List<TextFile> order(List<TextFile> migrations) {
        return plan(migrations, List.of()).files();
    }

    public static MigrationPlan plan(List<TextFile> migrations, List<ConfigFile> configs) {
        LiquibaseOrder order = new LiquibaseOrder();
        for (TextFile file : migrations) {
            order.files.put(file.path().toAbsolutePath().normalize(), file);
        }
        for (TextFile file : migrations) {
            if ((file.type() == TextFileType.LIQUIBASE_XML || file.type() == TextFileType.LIQUIBASE_YAML)
                    && file.lines().stream().anyMatch(line -> line.contains("include"))) {
                order.readIncludes(file);
            }
        }
        return order.visit(migrations, configs);
    }

    public void readIncludes(TextFile master) {
        if (master.type() == TextFileType.LIQUIBASE_XML) {
            XmlParser.parse(master.lines()).ifPresent(root -> {
                for (XmlElement child : root.children()) {
                    if (child.name().equals("include") || child.name().equals("includeAll")) {
                        boolean all = child.name().equals("includeAll");
                        connect(master, child.attribute(all ? "path" : "file"), all,
                                Boolean.parseBoolean(child.attribute(RELATIVE)), child.line(), Liquibase.filter(child::attribute));
                    }
                }
            });
        } else {
            for (YamlNode document : YamlParser.parse(master.lines()).orElse(List.of())) {
                for (YamlNode item : document.get("databaseChangeLog").items()) {
                    boolean all = item.get("includeAll").exists();
                    YamlNode child = item.get(all ? "includeAll" : "include");
                    if (child.exists()) {
                        connect(master, child.get(all ? "path" : "file").text(), all,
                                Boolean.parseBoolean(child.get(RELATIVE).text()), child.line(),
                                Liquibase.filter(name -> child.get(name).text()));
                    }
                }
            }
        }
    }

    public void connect(TextFile master, String raw, boolean directory, boolean relative, int line,
                        LiquibaseFilters.Selection filter) {
        List<TextFile> includes = new ArrayList<>();
        include(master, raw, directory, relative, includes);
        for (TextFile child : includes) {
            children.computeIfAbsent(master.path(), ignored -> new ArrayList<>()).add(new Include(line, child, filter));
            referenced.add(child.path());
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

    public MigrationPlan visit(List<TextFile> migrations, List<ConfigFile> configs) {
        Set<Path> ambiguous = MigrationPlan.ambiguousDirectories(migrations);
        Set<Path> visited = new HashSet<>();
        List<MigrationPlan.Script> ordered = new ArrayList<>();
        Map<Path, LiquibaseFilters> settings = new HashMap<>();
        // Циклы без корня разбираем отдельно, исключённые контекстом дочерние ветви не возвращаем.
        Set<Path> connected = new HashSet<>();
        for (TextFile file : migrations) {
            if (!referenced.contains(file.path())) {
                Deque<Path> paths = new ArrayDeque<>();
                paths.push(file.path());
                while (!paths.isEmpty()) {
                    Path path = paths.pop();
                    if (connected.add(path)) {
                        children.getOrDefault(path, List.of()).forEach(child -> paths.push(child.file().path()));
                    }
                }
            }
        }
        for (TextFile file : migrations) {
            if (referenced.contains(file.path()) && connected.contains(file.path())) {
                continue;
            }
            Path directory = file.path().getParent();
            boolean flyway = directory != null && !ambiguous.contains(directory) && FlywayVersion.of(file).isPresent();
            Path sequence = flyway ? directory : file.path();
            LiquibaseFilters filters = settings.computeIfAbsent(directory,
                    ignored -> LiquibaseFilters.of(configs, file.path()));
            append(file, sequence, filters, visited, ordered);
        }
        return new MigrationPlan(ordered);
    }

    public void append(TextFile root, Path sequence, LiquibaseFilters filters,
                       Set<Path> visited, List<MigrationPlan.Script> ordered) {
        Deque<Task> stack = new ArrayDeque<>();
        stack.push(new Task(root, 1, Integer.MAX_VALUE, "", false, true));
        while (!stack.isEmpty()) {
            Task task = stack.pop();
            TextFile file = task.file();
            if (!task.expand()) {
                ordered.add(new MigrationPlan.Script(file, sequence, task.from(), task.until(), filters,
                        task.labels(), task.conditional()));
                continue;
            }
            if (!visited.add(file.path())) {
                continue;
            }
            List<Include> includes = children.getOrDefault(file.path(), List.of());
            List<Integer> lines = includes.isEmpty() ? List.of() : Liquibase.changeSetLines(file);
            int next = task.until();
            // При обходе стека сначала выполняется фрагмент мастера перед include, затем дочерний журнал.
            for (Include child : includes.reversed()) {
                String context = child.filter().contexts();
                if (filters.excludesContext(context)) {
                    continue;
                }
                int after = next;
                if (lines.stream().anyMatch(line -> line >= child.line() && line < after)) {
                    stack.push(new Task(file, child.line(), next, task.labels(), task.conditional(), false));
                }
                next = child.line();
                String labels = child.filter().labels();
                if (!task.labels().isBlank()) {
                    labels = labels.isBlank() ? task.labels() : task.labels() + "," + labels;
                }
                boolean guarded = task.conditional() || !context.isBlank() || !labels.isBlank();
                stack.push(new Task(child.file(), 1, Integer.MAX_VALUE, labels, guarded, true));
            }
            stack.push(new Task(file, 1, next, task.labels(), task.conditional(), false));
        }
    }
}
