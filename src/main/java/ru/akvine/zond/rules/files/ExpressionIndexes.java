package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.SqlTokens;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Действующие индексы с простым выражением в первой позиции ключа. */
public final class ExpressionIndexes {
    private static final Pattern DDL = Pattern.compile("(?i)^\\s*(?:create|drop|alter)\\b");
    private final Map<Key, List<IndexFilter>> active = new HashMap<>();
    private final Modules modules;
    private final List<MigrationPlan.Script> files;
    private final Map<Path, ExpressionIndexes> byApplication = new HashMap<>();

    public record Key(String table, String column, String function) {
    }

    public record Entry(Key key, IndexFilter predicate) {
        public Entry renameColumn(String owner, String before, String after) {
            if (!key.table().equals(owner)) {
                return this;
            }
            String column = key.column().equals(before) ? after : key.column();
            return new Entry(new Key(owner, column, key.function()), predicate.renamed(before, after));
        }
    }

    public ExpressionIndexes(List<MigrationPlan.Script> files, Modules modules) {
        this.modules = modules;
        this.files = files;
        Map<String, Entry> indexes = new HashMap<>();
        for (MigrationPlan.Script file : files) {
            MigrationCursor cursor = new MigrationCursor(file);
            for (SqlStatements.Statement statement : cursor.statements()) {
                String text = statement.text();
                if (DDL.matcher(text).find()) {
                    cursor.advanceTo(statement.line());
                    apply(indexes, text, cursor.condition().isEmpty());
                }
            }
        }
        for (Entry entry : indexes.values()) {
            active.computeIfAbsent(entry.key(), ignored -> new ArrayList<>()).add(entry.predicate());
        }
    }

    public static ExpressionIndexes of(ScanContext context) {
        List<MigrationPlan.Script> files = DbSchema.of(context).scripts();
        Modules modules = Modules.of(context.sources());
        return context.indexes().module(ExpressionIndexes.class, () -> new ExpressionIndexes(files, modules));
    }

    /** Индекс соседнего сервиса не обеспечивает покрытие запроса в текущем модуле. */
    public synchronized ExpressionIndexes visibleFrom(Path file) {
        if (!modules.hasSeveralApplications()) {
            return this;
        }
        return modules.moduleOf(file).map(module -> byApplication.computeIfAbsent(module, ignored ->
                new ExpressionIndexes(files.stream().filter(migration -> !modules.areSeparate(migration.file().path(), file))
                        .toList(), modules))).orElse(this);
    }

    public boolean covers(String table, String column, String function) {
        return covers(table, column, function, Set.of());
    }

    public boolean covers(String table, String column, String function, Set<IndexFilter.Fact> facts) {
        Key key = new Key(table.toLowerCase(Locale.ROOT), column.toLowerCase(Locale.ROOT), function.toLowerCase(Locale.ROOT));
        List<IndexFilter> predicates = active.get(key);
        return predicates != null && predicates.stream().anyMatch(filter -> filter.covers(facts));
    }

    public boolean isEmpty() {
        return active.isEmpty();
    }

    public static void apply(Map<String, Entry> indexes, String text, boolean unconditional) {
        SqlTokens tokens = SqlTokens.parse(text);
        if (tokens.is(0, "drop") && tokens.is(1, "index")) {
            int start = tokens.is(2, "concurrently") ? 3 : 2;
            if (tokens.is(start, "if") && tokens.is(start + 1, "exists")) {
                start += 2;
            }
            while (tokens.identifier(start)) {
                int end = tokens.qualifiedNameEnd(start);
                indexes.remove(tokens.name(end));
                if (!tokens.is(end + 1, ",")) {
                    break;
                }
                start = end + 2;
            }
            return;
        }
        if (tokens.is(1, "table") && (tokens.is(0, "drop") || tokens.is(0, "alter"))) {
            int start = tokens.is(2, "if") ? 4 : 2;
            int end = tokens.qualifiedNameEnd(start);
            String owner = qualified(tokens, start, end);
            if (tokens.is(0, "drop")) {
                indexes.values().removeIf(entry -> entry.key().table().equals(owner));
            } else if (tokens.is(end + 1, "rename")) {
                if (tokens.is(end + 2, "to") && tokens.identifier(end + 3)) {
                    String renamed = tokens.name(end + 3);
                    indexes.replaceAll((id, entry) -> entry.key().table().equals(owner)
                            ? new Entry(new Key(renamed, entry.key().column(), entry.key().function()), entry.predicate())
                            : entry);
                } else {
                    int column = tokens.is(end + 2, "column") ? end + 3 : end + 2;
                    if (tokens.is(column + 1, "to") && tokens.identifier(column + 2)) {
                        indexes.replaceAll((id, entry) -> entry.renameColumn(owner, tokens.name(column), tokens.name(column + 2)));
                    }
                }
            } else if (tokens.is(end + 1, "drop")) {
                int field = tokens.is(end + 2, "column") ? end + 3 : end + 2;
                indexes.values().removeIf(entry -> entry.key().table().equals(owner)
                        && (entry.key().column().equals(tokens.name(field)) || entry.predicate().required().stream()
                        .anyMatch(fact -> fact.column().equals(tokens.name(field)))));
            }
            return;
        }
        int index = tokens.is(1, "unique") ? 2 : 1;
        if (!tokens.is(0, "create") || !tokens.is(index, "index")) {
            return;
        }
        int first = tokens.is(index + 1, "concurrently") ? index + 2 : index + 1;
        boolean optional = tokens.is(first, "if");
        if (optional) {
            first += 3;
        }
        int id = tokens.qualifiedNameEnd(first);
        if (!tokens.identifier(id) || !tokens.is(id + 1, "on")) {
            return;
        }
        String name = tokens.name(id);
        if (!unconditional || optional && indexes.containsKey(name)) {
            return;
        }
        indexes.remove(name);
        int table = id + 2;
        int end = tokens.qualifiedNameEnd(table);
        int open = tokens.is(end + 1, "using") && tokens.is(end + 2, "btree") ? end + 3 : end + 1;
        if (!tokens.identifier(table) || !tokens.is(open, "(")) {
            return;
        }
        int function = open + 1;
        while (tokens.is(function, "(")) {
            function++;
        }
        if (!tokens.identifier(function) || !tokens.is(function + 1, "(")) {
            return;
        }
        int column = function + 2;
        boolean grouped = tokens.is(column, "(");
        if (grouped) {
            column++;
        }
        if (!tokens.identifier(column) || grouped && !tokens.is(column + 1, ")")) {
            return;
        }
        int tail = column + (grouped ? 2 : 1);
        // В дампах PostgreSQL встречается lower((email)::text).
        if ((tokens.is(function, "lower") || tokens.is(function, "upper"))
                && tokens.is(tail, "::") && tokens.is(tail + 1, "text")) {
            tail += 2;
        }
        if (!tokens.is(tail, ")")) {
            return;
        }
        tail++;
        while (tokens.is(tail, ")") && tokens.depth(tail) > 0) {
            tail++;
        }
        if (tokens.is(tail, "asc") || tokens.is(tail, "desc")) {
            tail++;
        }
        if (tokens.is(tail, ",") || tokens.is(tail, ")")) {
            IndexFilter predicate = IndexFilter.condition(text, tokens, open);
            if (predicate != null) {
                Key key = new Key(qualified(tokens, table, end), tokens.name(column), tokens.name(function));
                indexes.put(name, new Entry(key, predicate));
            }
        }
    }

    public static String qualified(SqlTokens tokens, int start, int end) {
        return start == end ? tokens.name(start) : tokens.name(start) + "." + tokens.name(end);
    }
}
