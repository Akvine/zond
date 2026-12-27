package ru.akvine.zond.rules.files;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Версия SQL-миграции Flyway. V01_02_0 и V1.2 обозначают одну и ту же версию. */
public record FlywayVersion(List<String> parts) implements Comparable<FlywayVersion> {
    private static final Pattern VERSIONED = Pattern.compile("^V([0-9._]+?)__.*\\.sql$");
    private static final Pattern CQL_VERSION = Pattern.compile("(?i)^V([0-9._]+?)__.*\\.cql$");
    private static final Pattern SEPARATOR = Pattern.compile("[._]");
    private static final Pattern LEADING_ZEROS = Pattern.compile("^0+(?=[0-9])");
    private static final Pattern MIGRATIONS = Pattern.compile("(?i)flyway|migrations?");
    private static final Pattern UNDO = Pattern.compile("^U[0-9._]+__.*\\.sql$");

    public FlywayVersion {
        parts = List.copyOf(parts);
    }

    public static Optional<FlywayVersion> of(TextFile file) {
        if (file.type() != TextFileType.SQL) {
            return Optional.empty();
        }
        return number(VERSIONED.matcher(file.name()));
    }

    private static Optional<FlywayVersion> number(Matcher version) {
        if (!version.matches()) {
            return Optional.empty();
        }
        List<String> parts = new ArrayList<>();
        for (String part : SEPARATOR.split(version.group(1), -1)) {
            if (part.isEmpty()) {
                return Optional.empty();
            }
            parts.add(LEADING_ZEROS.matcher(part).replaceFirst(""));
        }
        while (parts.size() > 1 && parts.getLast().equals("0")) {
            parts.removeLast();
        }
        return Optional.of(new FlywayVersion(parts));
    }

    public static boolean inMigrationDirectory(Path file) {
        for (Path part : file) {
            if (MIGRATIONS.matcher(part.toString()).matches()) {
                return true;
            }
        }
        return false;
    }

    public static boolean isUndo(TextFile file) {
        return file.type() == TextFileType.SQL && UNDO.matcher(file.name()).matches()
                && inMigrationDirectory(file.path());
    }

    public record Migration(int position, TextFile file, FlywayVersion version) {
    }

    /** Сортируем только миграции одного каталога. Места остальных скриптов в списке не меняются. */
    public static List<TextFile> order(List<TextFile> migrations) {
        Map<Path, List<Migration>> directories = new HashMap<>();
        for (int position = 0; position < migrations.size(); position++) {
            TextFile file = migrations.get(position);
            Optional<FlywayVersion> version = file.type() == TextFileType.CQL
                    ? number(CQL_VERSION.matcher(file.name())) : of(file);
            boolean repeatable = file.type() == TextFileType.SQL && file.name().startsWith("R__");
            if (version.isPresent() || repeatable) {
                directories.computeIfAbsent(file.path().getParent(), ignored -> new ArrayList<>())
                        .add(new Migration(position, file, version.orElse(null)));
            }
        }
        if (directories.isEmpty()) {
            return migrations;
        }
        List<TextFile> sorted = new ArrayList<>(migrations);
        for (List<Migration> directory : directories.values()) {
            // Повторяемые R__... выполняются после всех версионных V...__.
            List<Migration> ordered = directory.stream().sorted(Comparator.comparing(Migration::version,
                    Comparator.nullsLast(Comparator.naturalOrder()))).toList();
            for (int index = 0; index < ordered.size(); index++) {
                sorted.set(directory.get(index).position(), ordered.get(index).file());
            }
        }
        return List.copyOf(sorted);
    }

    @Override
    public int compareTo(FlywayVersion other) {
        for (int index = 0; index < Math.min(parts.size(), other.parts.size()); index++) {
            String left = parts.get(index);
            String right = other.parts.get(index);
            // Номер может содержать метку времени, которая не помещается в long.
            int order = Integer.compare(left.length(), right.length());
            if (order == 0) {
                order = left.compareTo(right);
            }
            if (order != 0) {
                return order;
            }
        }
        return Integer.compare(parts.size(), other.parts.size());
    }

    @Override
    public String toString() {
        return String.join(".", parts);
    }
}
