package ru.akvine.zond.loaders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** Локальные ссылки репозитория. Список и вершины веток читаются одной командой, без fetch. */
public final class GitBranches {
    private static final String HEADS = "refs/heads/";
    private static final String REMOTES = "refs/remotes/";
    private static final String DEFAULT_REMOTE = REMOTES + "origin/HEAD";
    private static final Pattern FORBIDDEN = Pattern.compile("[\\x00-\\x20\\x7f~^:?*\\[\\\\]");

    private GitBranches() {
    }

    public record Catalog(List<String> names, String current, String defaultBase) {
        public Catalog {
            names = List.copyOf(names);
        }
    }

    public record References(Catalog catalog, Map<String, String> commits) {
        public References {
            commits = Map.copyOf(commits);
        }
    }

    public static String validate(String branch) {
        String name = branch == null ? "" : branch.trim();
        if (name.isEmpty()) {
            return "";
        }
        if (name.startsWith("-") || name.endsWith(".") || name.contains("..") || name.contains("@{")
                || name.equals("@") || FORBIDDEN.matcher(name).find()) {
            throw invalidName();
        }
        for (String part : name.split("/", -1)) {
            if (part.isEmpty() || part.startsWith(".") || part.endsWith(".lock")) {
                throw invalidName();
            }
        }
        return name;
    }

    public static IllegalArgumentException invalidName() {
        return new IllegalArgumentException("Некорректное имя ветки Git. Выберите ветку из списка проекта.");
    }

    public static Optional<Catalog> list(Path target) {
        return references(target).map(References::catalog);
    }

    public static Optional<References> references(Path target) {
        Path directory = directoryOf(target);
        if (!Files.isDirectory(directory) || GitCommand.run(directory, "rev-parse", "--is-inside-work-tree")
                .map(String::trim).filter("true"::equals).isEmpty()) {
            return Optional.empty();
        }
        String listing = GitCommand.run(directory, "for-each-ref", "--sort=refname",
                        "--format=%(refname)%09%(objectname)%09%(symref)", "refs/heads", "refs/remotes")
                .orElseThrow(() -> new IllegalStateException("Не удалось получить список веток Git."));
        String current = GitCommand.run(directory, "symbolic-ref", "--quiet", "HEAD")
                .map(String::trim).filter(ref -> ref.startsWith(HEADS))
                .map(ref -> ref.substring(HEADS.length())).orElse("");
        Map<String, String> commits = new LinkedHashMap<>();
        Map<String, String> labels = new LinkedHashMap<>();
        String remoteHead = "";
        for (String line : listing.lines().toList()) {
            String[] fields = line.split("\t", -1);
            String ref = fields[0];
            if (ref.equals(DEFAULT_REMOTE)) {
                remoteHead = fields[2];
            }
            if (!fields[2].isEmpty()) {
                continue;
            }
            String label = ref.substring(ref.startsWith(HEADS) ? HEADS.length() : REMOTES.length());
            // У локальной ветки может быть то же имя, что и у удалённой, например origin/main.
            if (commits.containsKey(label)) {
                label = ref;
            }
            labels.put(ref, label);
            commits.put(label, fields[1]);
        }
        String primary = labels.getOrDefault(remoteHead, "");
        if (primary.isEmpty()) {
            primary = List.of("main", "master", "origin/main", "origin/master", "develop").stream()
                    .filter(commits::containsKey).findFirst().orElse("");
        }
        return Optional.of(new References(new Catalog(List.copyOf(commits.keySet()), current, primary), commits));
    }

    public static Path directoryOf(Path target) {
        Path absolute = target.toAbsolutePath().normalize();
        return Files.isRegularFile(absolute) ? absolute.getParent() : absolute;
    }

    public static String suggestBase(Catalog catalog, String branch) {
        String base = catalog.defaultBase();
        if (base.isEmpty() && catalog.names().contains(catalog.current())) {
            base = catalog.current();
        }
        if (base.equals(branch) || base.equals("origin/" + branch) || branch.equals("origin/" + base)) {
            return "";
        }
        return base;
    }
}
