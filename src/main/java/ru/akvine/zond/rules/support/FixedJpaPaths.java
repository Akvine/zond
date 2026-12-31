package ru.akvine.zond.rules.support;

import ru.akvine.zond.rules.support.sql.PredicatePaths;
import ru.akvine.zond.rules.support.sql.QuerySpan;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Свойства корневой сущности, для которых все альтернативы WHERE задают одно и то же значение. */
public final class FixedJpaPaths {
    private static final Set<String> END = Set.of("order", "group", "having", "limit", "offset", "fetch");
    private static final Set<String> COMBINED = Set.of("union", "intersect", "except");
    private static final int MAX_FIELDS = 8;
    private static final Set<String> RESERVED = Set.of("where", "order", "group", "on", "with", "left", "right",
            "outer", "inner", "join", "cross", "full", "fetch");
    private final Map<String, String> aliases = new HashMap<>();
    private final SqlTokens sql;

    public FixedJpaPaths(String alias, SqlTokens sql) {
        this.sql = sql;
        aliases.put(alias, "");
        joins();
    }

    public static Map<String, String> of(String query) {
        return RepositoryFetch.rootAlias(query).map(root -> new FixedJpaPaths(root, SqlTokens.parse(query)).values())
                .orElse(Map.of());
    }

    public void joins() {
        for (int i = 0; i < sql.size() && aliases.size() <= 64; i++) {
            if (sql.depth(i) != 0 || !sql.is(i, "join")) {
                continue;
            }
            int start = sql.is(i + 1, "fetch") ? i + 2 : i + 1;
            int end = sql.qualifiedNameEnd(start) + 1;
            int key = sql.is(end, "as") ? end + 1 : end;
            if (end - start > 2 * MAX_FIELDS + 1 || !sql.identifier(key) || RESERVED.contains(sql.symbol(key))) {
                continue;
            }
            String prefix = path(start, end);
            if (prefix != null && prefix.length() <= 512) {
                aliases.putIfAbsent(sql.name(key), prefix);
            }
        }
    }

    public Map<String, String> values() {
        int start = sql.find(0, 0, "where");
        if (start < 0) {
            return Map.of();
        }
        int end = sql.size();
        for (int i = start + 1; i < sql.size(); i++) {
            if (sql.depth(i) != 0) {
                continue;
            }
            if (COMBINED.contains(sql.symbol(i))) {
                return Map.of();
            }
            if (END.contains(sql.symbol(i)) && !sql.is(i - 1, ".")) {
                end = Math.min(end, i);
            }
        }
        Map<String, String> common = null;
        for (List<QuerySpan> branch : new PredicatePaths(sql).alternatives(new QuerySpan(start + 1, end))) {
            Map<String, String> fixed = new HashMap<>();
            for (QuerySpan term : branch) {
                add(fixed, term);
            }
            if (common == null) {
                common = fixed;
            } else {
                common.entrySet().retainAll(fixed.entrySet());
            }
            if (common.isEmpty()) {
                return Map.of();
            }
        }
        return common == null ? Map.of() : Map.copyOf(common);
    }

    public void add(Map<String, String> known, QuerySpan term) {
        int start = term.start();
        int end = term.end();
        if (term.size() < 5 || term.size() > MAX_FIELDS * 2 + 5) {
            return;
        }
        if (sql.is(start + 1, "=")) {
            addEquality(known, start + 2, end, start);
        } else if (sql.is(end - 2, "=")) {
            addEquality(known, start, end - 2, end - 1);
        } else if (sql.is(end - 4, "in") && sql.is(end - 3, "(") && sql.is(end - 1, ")")) {
            // IN (:ids) может развернуться в целую коллекцию.
            if (numeric(end - 2)) {
                addEquality(known, start, end - 4, end - 2);
            }
        } else if (sql.is(end - 2, "is") && sql.is(end - 1, "null")) {
            String name = path(start, end - 2);
            if (name != null) {
                known.put(name, "null");
            }
        }
    }

    public void addEquality(Map<String, String> known, int start, int end, int value) {
        String literal = sql.symbol(value);
        if (!numeric(value) && !literal.startsWith(":") && !literal.startsWith("?")) {
            return;
        }
        String name = path(start, end);
        if (name != null) {
            // У позиционных параметров без номера и у скрытых строковых литералов различаем место записи.
            known.put(name, literal.equals("?") ? "@" + value : literal);
        }
    }

    public boolean numeric(int index) {
        String token = sql.symbol(index);
        return !token.isEmpty() && token.chars().allMatch(Character::isDigit);
    }

    public String path(int start, int end) {
        String prefix = aliases.get(sql.name(start));
        if (end - start < 3 || (end - start) % 2 == 0 || prefix == null) {
            return null;
        }
        StringBuilder result = new StringBuilder(prefix);
        for (int i = start + 1; i < end; i += 2) {
            if (!sql.is(i, ".") || !sql.identifier(i + 1)) {
                return null;
            }
            if (!result.isEmpty()) {
                result.append('.');
            }
            result.append(sql.name(i + 1));
        }
        return result.toString();
    }
}
