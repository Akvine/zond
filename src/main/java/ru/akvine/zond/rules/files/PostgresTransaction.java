package ru.akvine.zond.rules.files;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Один снимок до BEGIN, точки сохранения запоминают только позицию в журнале изменений. */
public final class PostgresTransaction<T> {
    private static final Pattern START = Pattern.compile(
            "(?i)^(?:begin(?: work| transaction)?|start transaction)(?:$| (?:isolation|read|deferrable|not)\\b.*)");
    private static final Pattern END = Pattern.compile(
            "(?i)^(?:commit|end|rollback|abort)(?: work| transaction)?(?: and (?:no )?chain)?$");
    private static final Pattern SAVEPOINT = Pattern.compile(
            "(?i)^(savepoint|release(?: savepoint)?|rollback(?: work| transaction)? to(?: savepoint)?) ([\\w$]+)$");

    public record Point(String name, int size) {
    }

    private final UnaryOperator<T> copy;
    private final List<Consumer<T>> log = new ArrayList<>();
    private final List<Point> points = new ArrayList<>();
    private T initial;

    public PostgresTransaction(UnaryOperator<T> copy) {
        this.copy = copy;
    }

    public static boolean starts(String command) {
        return START.matcher(command).matches();
    }

    public static boolean ends(String command) {
        return END.matcher(command).matches();
    }

    public static boolean chained(String command) {
        return command.toLowerCase(Locale.ROOT).endsWith(" and chain");
    }

    public static boolean rollsBack(String text) {
        return text.regionMatches(true, 0, "rollback", 0, 8) || text.regionMatches(true, 0, "abort", 0, 5);
    }

    public T before(T current, String command) {
        if (initial == null) {
            if (starts(command)) {
                initial = current;
                return copy.apply(current);
            }
            return current;
        }
        if (ends(command)) {
            T result = rollsBack(command) ? initial : current;
            log.clear();
            points.clear();
            initial = chained(command) ? result : null;
            return initial == null ? result : copy.apply(initial);
        }
        Matcher point = SAVEPOINT.matcher(command);
        if (!point.matches()) {
            return current;
        }
        String name = point.group(2).toLowerCase(Locale.ROOT);
        String action = point.group(1).toLowerCase(Locale.ROOT);
        if (action.equals("savepoint")) {
            points.add(new Point(name, log.size()));
            return current;
        }
        for (int i = points.size() - 1; i >= 0; i--) {
            Point saved = points.get(i);
            if (!saved.name().equals(name)) {
                continue;
            }
            if (action.startsWith("release")) {
                points.subList(i, points.size()).clear();
                return current;
            }
            points.subList(i + 1, points.size()).clear();
            log.subList(saved.size(), log.size()).clear();
            T restored = copy.apply(initial);
            log.forEach(change -> change.accept(restored));
            return restored;
        }
        return current;
    }

    public void remember(Consumer<T> change) {
        if (initial != null) {
            log.add(change);
        }
    }
}
