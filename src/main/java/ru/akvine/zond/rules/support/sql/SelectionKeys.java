package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.SelectTables.Column;
import ru.akvine.zond.rules.support.sql.SelectTables.Join;
import ru.akvine.zond.rules.support.sql.SelectTables.Source;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Верхняя граница по ограничениям PRIMARY KEY и UNIQUE, видимым в текущем модуле.
 * Ссылки на колонки предыдущих таблиц известны только для очередной строки левой части JOIN. */
public final class SelectionKeys {
    private static final int MAX_ROWS = 8;
    private static final int MAX_TABLES = 12;
    private static final int MAX_DEPTH = 12;
    private static final int MANY = MAX_ROWS + 1;
    private static final List<Map<String, Integer>> UNKNOWN = List.of(Map.of());
    private static final Set<String> EXPANDS = Set.of("unnest", "generate_series", "json_table", "json_each",
            "jsonb_each", "json_array_elements", "jsonb_array_elements", "rollup", "cube", "grouping");
    private final Set<Source> previous = Collections.newSetFromMap(new IdentityHashMap<>());
    private final SelectBlock block;
    private final SelectPredicates predicates;
    private final SqlTokens sql;

    public SelectionKeys(SelectBlock block) {
        this.block = block;
        this.predicates = new SelectPredicates(block);
        this.sql = block.sql();
    }

    public boolean small() {
        List<Source> sources = block.tables().sources();
        if (sources.isEmpty() || sources.size() > MAX_TABLES || block.part("where").empty()
                || block.end() < sql.size() && !sql.is(block.end(), ";")) {
            return false;
        }
        for (int i = block.start(); i < block.end(); i++) {
            if (EXPANDS.contains(sql.symbol(i))) {
                return false;
            }
        }
        int rows = 1;
        for (Source source : sources) {
            if (source.table() == null || source.using() || source.join() == Join.RIGHT || source.join() == Join.FULL) {
                return false;
            }
            List<List<String>> keys = source.table().declaredUniqueKeys();
            if (keys.isEmpty()) {
                return false;
            }
            List<Map<String, Integer>> alternatives = constraints(source, block.part("where"), 0);
            if (!source.condition().empty()) {
                alternatives = and(alternatives, constraints(source, source.condition(), 0));
            }
            int perRow = 0;
            for (Map<String, Integer> fixed : alternatives) {
                perRow += upperBound(keys, fixed);
                if (perRow > MAX_ROWS) {
                    return false;
                }
            }
            rows *= perRow;
            if (rows > MAX_ROWS) {
                return false;
            }
            previous.add(source);
        }
        return true;
    }

    public static int upperBound(List<List<String>> keys, Map<String, Integer> fixed) {
        int result = MANY;
        for (List<String> key : keys) {
            int combinations = 1;
            for (String column : key) {
                combinations *= fixed.getOrDefault(column.toLowerCase(Locale.ROOT), MANY);
                if (combinations >= result) {
                    break;
                }
            }
            result = Math.min(result, combinations);
        }
        return result;
    }

    /** Каждый элемент представляет одну альтернативу OR. Ограничение вне скобок действует во всех ветвях. */
    public List<Map<String, Integer>> constraints(Source source, QuerySpan predicate, int depth) {
        QuerySpan condition = predicate.unwrap(block.query());
        if (condition.empty() || depth >= MAX_DEPTH || condition.find(sql, "case") >= 0) {
            return UNKNOWN;
        }
        List<QuerySpan> alternatives = predicates.split(condition, "or");
        if (alternatives.size() > MAX_ROWS) {
            return UNKNOWN;
        }
        if (alternatives.size() > 1) {
            List<Map<String, Integer>> paths = new ArrayList<>();
            for (QuerySpan alternative : alternatives) {
                paths.addAll(constraints(source, alternative, depth + 1));
                if (paths.size() > MAX_ROWS) {
                    return UNKNOWN;
                }
            }
            return paths;
        }
        List<QuerySpan> terms = predicates.split(condition, "and");
        if (terms.size() > 1) {
            List<Map<String, Integer>> paths = UNKNOWN;
            for (QuerySpan term : terms) {
                paths = and(paths, constraints(source, term, depth + 1));
            }
            return paths;
        }
        int equals = condition.find(sql, "=");
        if (equals > condition.start() && equals + 1 < condition.end()) {
            QuerySpan left = new QuerySpan(condition.start(), equals);
            QuerySpan right = new QuerySpan(equals + 1, condition.end());
            if (fixed(right)) {
                return key(source, left, 1);
            }
            if (fixed(left)) {
                return key(source, right, 1);
            }
        }
        int in = condition.find(sql, "in");
        if (in > condition.start() && sql.is(in + 1, "(") && block.query().pair(in + 1) == condition.end() - 1) {
            List<QuerySpan> values = new QuerySpan(in + 2, condition.end() - 1).items(sql);
            // Именованный параметр IN может разворачиваться в список произвольной длины.
            if (!values.isEmpty() && values.size() <= MAX_ROWS && values.stream().allMatch(item -> fixed(item)
                    && !sql.symbol(item.withoutCast(block.query()).start()).startsWith(":"))) {
                return key(source, new QuerySpan(condition.start(), in), values.size());
            }
        }
        return UNKNOWN;
    }

    public List<Map<String, Integer>> key(Source source, QuerySpan name, int size) {
        Column column = block.tables().column(name);
        if (column == null || column.source() != source || !column.known()) {
            return UNKNOWN;
        }
        return List.of(Map.of(column.name(), size));
    }

    public boolean fixed(QuerySpan term) {
        QuerySpan value = term.withoutCast(block.query());
        if (value.size() == 1) {
            String symbol = sql.symbol(value.start());
            return !symbol.isEmpty() && (symbol.startsWith("?") || symbol.startsWith(":")
                    || Character.isDigit(symbol.charAt(0)) || symbol.equals("true") || symbol.equals("false"));
        }
        Column column = block.tables().column(value);
        return column != null && previous.contains(column.source()) && column.known();
    }

    public static List<Map<String, Integer>> and(List<Map<String, Integer>> left, List<Map<String, Integer>> right) {
        if (left == UNKNOWN || right == UNKNOWN) {
            return left == UNKNOWN ? right : left;
        }
        if (left.size() * right.size() > MAX_ROWS) {
            return UNKNOWN;
        }
        List<Map<String, Integer>> result = new ArrayList<>();
        for (Map<String, Integer> a : left) {
            for (Map<String, Integer> b : right) {
                Map<String, Integer> merged = new HashMap<>(a);
                b.forEach((column, size) -> merged.merge(column, size, Math::min));
                result.add(merged);
            }
        }
        return result;
    }
}
