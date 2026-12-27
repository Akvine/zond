package ru.akvine.zond.rules.support.jdbc;

import com.github.javaparser.ast.Node;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.MigrationPlan;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.support.QueryParameters;
import ru.akvine.zond.rules.support.SpringJdbcParameters;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Сигнатуры JDBC-вызовов и видимые миграции. Неоднозначные перегрузки не задают направления параметров. */
public final class RoutineDeclarations {
    private static final int MAX_BINDINGS = 4_096;
    private static final Set<String> DDL = Set.of("create", "alter", "drop");

    public enum Mode {
        IN, OUT, INOUT, UNKNOWN
    }

    public record Call(String name, List<Mode> positions) {
        public Mode at(int index) {
            return positions.get(index - 1);
        }
    }

    public record Signature(String name, boolean function, int arity) {
    }

    public static final class Catalog {
        private final Map<Signature, List<Mode>> choices = new HashMap<>();
        private final Set<String> uncertain = new HashSet<>();

        public Catalog(DbSchema schema) {
            for (MigrationPlan.Script script : schema.scripts()) {
                for (SqlStatements.Statement statement : script.statements()) {
                    accept(statement.text(), script.conditional());
                }
            }
        }

        private void accept(String text, boolean conditional) {
            if (!(text.regionMatches(true, 0, "create", 0, 6)
                    || text.regionMatches(true, 0, "drop", 0, 4)
                    || text.regionMatches(true, 0, "alter", 0, 5))) {
                return;
            }
            SqlTokens sql = SqlTokens.parse(text);
            int kind = sql.is(1, "or") && sql.is(2, "replace") ? 3 : 1;
            boolean function = sql.is(kind, "function");
            if (!DDL.contains(sql.symbol(0)) || !function && !sql.is(kind, "procedure")) {
                return;
            }
            int start = kind + 1;
            if (sql.is(start, "if")) {
                start += sql.is(start + 1, "not") ? 3 : 2;
            }
            String name = qualified(sql, start);
            if (name.isEmpty()) {
                return;
            }
            int open = sql.qualifiedNameEnd(start) + 1;
            int close = sql.close(open);
            if (conditional || !sql.is(0, "create") || close < 0) {
                uncertain.add(name);
                return;
            }
            List<Mode> modes = new ArrayList<>();
            for (int i = open + 1; i < close; i++) {
                if (i != open + 1 && !(sql.is(i - 1, ",") && sql.depth(i - 1) == 1)) {
                    continue;
                }
                if (sql.is(i, "variadic")) {
                    uncertain.add(name);
                    return;
                }
                Mode mode = mode(sql, i);
                if (function && mode != Mode.IN) {
                    // Возвращаемые наборы и OUT-параметры функций зависят от протокола драйвера.
                    uncertain.add(name);
                    return;
                }
                modes.add(mode);
            }
            Signature key = new Signature(name, function, modes.size());
            List<Mode> previous = choices.putIfAbsent(key, List.copyOf(modes));
            if (previous != null && !previous.equals(modes)) {
                uncertain.add(name);
            }
        }

        private static Mode mode(SqlTokens sql, int first) {
            if (sql.is(first, "inout") || sql.is(first, "in") && sql.is(first + 1, "out")) {
                return Mode.INOUT;
            }
            if (sql.is(first, "out")) {
                return Mode.OUT;
            }
            return Mode.IN;
        }

        public Optional<List<Mode>> lookup(Signature key) {
            if (uncertain.contains(key.name())) {
                return Optional.empty();
            }
            return Optional.ofNullable(choices.get(key));
        }
    }

    private final DbSchema database;
    private final Map<DbSchema, Catalog> catalogs = new IdentityHashMap<>();

    public RoutineDeclarations(DbSchema database) {
        this.database = database;
    }

    public Optional<Call> parse(String text, Node site) {
        SqlTokens sql = SqlTokens.parse(text);
        int start = sql.is(0, "{") ? 1 : 0;
        boolean result = sql.is(start, "?") && sql.is(start + 1, "=");
        int command = result ? start + 2 : start;
        if (!sql.singleStatement() || !sql.is(command, "call") || !sql.identifier(command + 1)) {
            return Optional.empty();
        }
        String name = qualified(sql, command + 1);
        QueryParameters parameters = SpringJdbcParameters.parse(text, false).orElse(null);
        if (parameters == null || parameters.tokens().size() > MAX_BINDINGS
                || parameters.tokens().stream().anyMatch(marker -> !marker.value().equals("?"))) {
            return Optional.empty();
        }
        int count = parameters.tokens().size() - (result ? 1 : 0);
        if (count < 0) {
            return Optional.empty();
        }
        List<Mode> positions = new ArrayList<>(count + 1);
        if (result) {
            positions.add(Mode.OUT);
        }
        Optional<List<Mode>> modes = Optional.empty();
        int open = sql.qualifiedNameEnd(command + 1) + 1;
        if (!name.isEmpty() && allPlaceholders(sql, open, count)) {
            DbSchema schema = database.visibleFrom(site);
            modes = catalogs.computeIfAbsent(schema, Catalog::new).lookup(new Signature(name, result, count));
        }
        positions.addAll(modes.orElseGet(() -> Collections.nCopies(count, Mode.UNKNOWN)));
        return Optional.of(new Call(name, List.copyOf(positions)));
    }

    private static boolean allPlaceholders(SqlTokens sql, int open, int count) {
        int close = sql.close(open);
        if (close < 0 || close - open != Math.max(1, 2 * count)) {
            return false;
        }
        for (int i = open + 1; i < close; i++) {
            if (!sql.is(i, (i - open) % 2 == 1 ? "?" : ",")) {
                return false;
            }
        }
        return true;
    }

    private static String qualified(SqlTokens sql, int start) {
        if (!sql.identifier(start)) {
            return "";
        }
        int end = sql.qualifiedNameEnd(start);
        StringBuilder name = new StringBuilder();
        for (int index = start; index <= end; index++) {
            if (sql.tokens().get(index).quoted()) {
                return "";
            }
            name.append(sql.symbol(index));
        }
        return name.toString();
    }
}
