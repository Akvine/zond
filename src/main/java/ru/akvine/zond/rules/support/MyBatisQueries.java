package ru.akvine.zond.rules.support;

import ru.akvine.zond.models.TextFile;

import javax.xml.stream.XMLStreamException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.QueryFragments.EMPTY;
import static ru.akvine.zond.rules.support.QueryFragments.UNKNOWN;
import static ru.akvine.zond.rules.support.QueryFragments.UNREACHABLE;

/** Разворачивает локальные фрагменты и конечные ветви XML без исполнения OGNL. */
public final class MyBatisQueries {
    private static final Set<String> COMMANDS = Set.of("select", "update", "insert", "delete");
    private static final Pattern NULL_TEST = Pattern.compile("([\\w.]+)\\s*(!=|==)\\s*null");
    private static final Pattern PARAMETER = Pattern.compile("#\\{[^{}]+}");
    private static final Pattern CONJUNCTION = Pattern.compile("(?i)^(?:AND|OR)\\s+");
    private static final int MAX_NODES = 1024;
    private static final QueryFragments SPACE = QueryFragments.text(" ");
    private final Map<String, MapperTag> fragments = new HashMap<>();
    private final Set<String> ambiguous = new HashSet<>();
    private final Map<String, Long> conditions = new HashMap<>();
    private final String namespace;
    private int steps;

    public MyBatisQueries(MapperTag mapper) {
        namespace = mapper.attribute("namespace");
        for (MapperTag tag : mapper.children()) {
            if (tag.name().equals("sql")) {
                String id = tag.attribute("id");
                if (fragments.putIfAbsent(id, tag) != null) {
                    ambiguous.add(id);
                }
            }
        }
    }

    public static MapperTag parse(TextFile file) {
        MapperTag mapper;
        try {
            mapper = MapperTag.parse(String.join("\n", file.lines()));
        } catch (XMLStreamException | IllegalArgumentException ignored) {
            // Неполный документ не доказывает, что в команде отсутствует условие.
            return null;
        }
        return mapper != null && mapper.name().equals("mapper") ? mapper : null;
    }

    public static boolean statement(MapperTag tag) {
        return COMMANDS.contains(tag.name());
    }

    public static void collect(TextFile file, List<SqlSources.Query> target) {
        MapperTag mapper = parse(file);
        if (mapper == null) {
            return;
        }
        MyBatisQueries engine = new MyBatisQueries(mapper);
        for (MapperTag statement : mapper.children()) {
            if (!statement(statement)) {
                continue;
            }
            engine.steps = 0;
            engine.conditions.clear();
            for (String sql : engine.body(statement, 0).texts()) {
                if (!sql.isBlank() && !sql.contains("${")) {
                    String query = PARAMETER.matcher(sql).replaceAll("?").strip();
                    target.add(new SqlSources.Query(file.path(), statement.line(), query, Optional.empty(), true));
                }
            }
        }
    }

    public QueryFragments body(MapperTag tag, int depth) {
        if (depth >= MapperTag.MAX_DEPTH || ++steps > MAX_NODES) {
            return UNKNOWN;
        }
        QueryFragments result = EMPTY;
        for (MapperTag child : tag.children()) {
            if (++steps > MAX_NODES) {
                return UNKNOWN;
            }
            result = result.append(SPACE).append(render(child, depth + 1));
            if (!result.complete()) {
                return UNKNOWN;
            }
        }
        return result;
    }

    public QueryFragments render(MapperTag tag, int depth) {
        return switch (tag.name()) {
            case "#text" -> QueryFragments.text(tag.text());
            case "if" -> {
                QueryFragments yes = guard(tag, true);
                yield (yes == UNREACHABLE ? yes : yes.append(body(tag, depth))).union(guard(tag, false));
            }
            case "choose" -> choose(tag, depth);
            case "include" -> include(tag, depth);
            case "where" -> body(tag, depth).transform(text -> text.isBlank() ? ""
                    : "WHERE " + CONJUNCTION.matcher(text.strip()).replaceFirst(""));
            case "set" -> body(tag, depth).transform(text -> trim(text, "SET", "", ",", ","));
            case "trim" -> body(tag, depth).transform(text -> trim(text, tag.attribute("prefix"),
                    tag.attribute("suffix"), tag.attribute("prefixOverrides"), tag.attribute("suffixOverrides")));
            case "bind", "selectKey" -> EMPTY;
            default -> UNKNOWN;
        };
    }

    public QueryFragments include(MapperTag tag, int depth) {
        String id = tag.attribute("refid");
        if (id.startsWith(namespace + ".")) {
            id = id.substring(namespace.length() + 1);
        }
        MapperTag fragment = fragments.get(id);
        if (fragment == null || ambiguous.contains(id) || !tag.children().isEmpty()) {
            return UNKNOWN;
        }
        return body(fragment, depth);
    }

    public QueryFragments choose(MapperTag tag, int depth) {
        QueryFragments paths = EMPTY;
        QueryFragments result = UNREACHABLE;
        for (MapperTag clause : tag.children()) {
            if (paths == UNREACHABLE) {
                break;
            }
            if (clause.name().equals("otherwise")) {
                return result.union(paths.append(body(clause, depth)));
            }
            if (!clause.name().equals("when")) {
                return UNKNOWN;
            }
            QueryFragments selected = paths.append(guard(clause, true));
            if (selected != UNREACHABLE) {
                result = result.union(selected.append(body(clause, depth)));
            }
            paths = paths.append(guard(clause, false));
        }
        return result.union(paths);
    }

    public QueryFragments guard(MapperTag tag, boolean expected) {
        String key = tag.attribute("test").strip();
        if (key.isEmpty()) {
            return UNKNOWN;
        }
        if (key.equals("true") || key.equals("false")) {
            return Boolean.parseBoolean(key) == expected ? EMPTY : UNREACHABLE;
        }
        Matcher nullTest = NULL_TEST.matcher(key);
        if (nullTest.matches()) {
            key = nullTest.group(1) + " == null";
            expected = expected == nullTest.group(2).equals("==");
        } else if (key.startsWith("!") && key.substring(1).strip().matches("[\\w.]+")) {
            key = key.substring(1).strip();
            expected = !expected;
        }
        if (conditions.size() == Long.SIZE && !conditions.containsKey(key)) {
            return UNKNOWN;
        }
        return EMPTY.under(conditions.computeIfAbsent(key, ignored -> 1L << conditions.size()), expected);
    }

    public static String trim(String input, String prefix, String suffix, String starts, String ends) {
        String text = input.strip();
        if (text.isEmpty()) {
            return "";
        }
        for (String remove : starts.split("\\|")) {
            if (!remove.isEmpty() && text.regionMatches(true, 0, remove, 0, remove.length())) {
                text = text.substring(remove.length()).stripLeading();
                break;
            }
        }
        for (String remove : ends.split("\\|")) {
            int offset = text.length() - remove.length();
            if (!remove.isEmpty() && offset >= 0 && text.regionMatches(true, offset, remove, 0, remove.length())) {
                text = text.substring(0, offset).stripTrailing();
                break;
            }
        }
        return prefix + " " + text + " " + suffix;
    }
}
