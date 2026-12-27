package ru.akvine.zond.rules.files;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Только явные дуги графа JPMS в аргументах javac. Произвольные параметры сборки не сохраняются. */
public final class JavacModules {
    private static final String READS = "--add-reads";
    private static final String EXPORTS = "--add-exports";
    public static final JavacModules EMPTY = new JavacModules();

    private final Map<String, Set<String>> reads = new HashMap<>();
    private final Map<String, Set<String>> exports = new HashMap<>();

    private JavacModules() {
    }

    public static JavacModules parse(List<String> arguments) {
        if (arguments.isEmpty()) {
            return EMPTY;
        }
        JavacModules graph = new JavacModules();
        for (int i = 0; i < arguments.size(); i++) {
            String argument = arguments.get(i).trim();
            int split = argument.indexOf('=');
            String key = split < 0 ? argument : argument.substring(0, split);
            if (!key.equals(READS) && !key.equals(EXPORTS)) {
                continue;
            }
            if (split < 0 && i + 1 == arguments.size()) {
                break;
            }
            String edge = split < 0 ? arguments.get(++i) : argument.substring(split + 1);
            graph.add(key.equals(READS) ? graph.reads : graph.exports, edge);
        }
        return graph;
    }

    public Set<String> reads(String module) {
        return Set.copyOf(reads.getOrDefault(module, Set.of()));
    }

    public boolean exportedTo(String owner, String pkg, String consumer) {
        return exports.getOrDefault(owner + "/" + pkg, Set.of()).contains(consumer);
    }

    private void add(Map<String, Set<String>> target, String edge) {
        int split = edge.indexOf('=');
        if (split <= 0 || edge.length() > 8192 || edge.indexOf('$') >= 0) {
            return;
        }
        String from = edge.substring(0, split);
        for (String name : edge.substring(split + 1).split(",")) {
            if (!name.isBlank() && !name.equals("ALL-UNNAMED")) {
                target.computeIfAbsent(from, ignored -> new HashSet<>()).add(name);
            }
        }
    }
}
