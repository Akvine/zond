package ru.akvine.zond.rules.files;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.parsers.XmlParser;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlParser;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Сведения, которые пропадают при переводе Liquibase в SQL. */
public final class MigrationGuards {
    private static final Pattern COUNT = Pattern.compile(
            "(?i)^\\s*select\\s+count\\s*\\(\\s*\\*\\s*\\)\\s+from\\s+(\\w+(?:\\.\\w+)*)\\s*;?\\s*$");
    private static final Pattern MISSING = Pattern.compile(
            "(?i)^\\s*select\\s+count\\s*\\(\\s*\\*\\s*\\)\\s+from\\s+(\\w+(?:\\.\\w+)*)"
                    + "\\s+where\\s+(\\w+)\\s+is\\s+null\\s*;?\\s*$");
    private static final Pattern CHECK = Pattern.compile(
            "(?i)^\\s*--\\s*precondition-sql-check\\s+expectedResult:0\\s+(.+)$");
    private static final Pattern PRECONDITIONS = Pattern.compile("(?i)^\\s*--\\s*preconditions\\b.*");
    private static final Set<String> TRANSLATED = Set.of("createTable", "dropTable", "addColumn", "dropColumn",
            "renameColumn", "renameTable", "addNotNullConstraint", "dropNotNullConstraint", "modifyDataType",
            "addPrimaryKey", "addForeignKeyConstraint", "addUniqueConstraint", "createIndex", "dropIndex",
            "dropForeignKeyConstraint", "dropUniqueConstraint", "update", "delete", "sql", "rollback",
            "preConditions", "comment", "validCheckSum");
    private final TextFile file;
    private final boolean formatted;
    private final Map<Integer, Set<String>> emptyChecks = new HashMap<>();
    private final Map<Integer, Set<String>> filledChecks = new HashMap<>();
    private final NavigableSet<Integer> unknownOperations = new TreeSet<>();
    private final Set<Integer> supplied = new HashSet<>();
    private final NavigableSet<Integer> conditionalCreates = new TreeSet<>();

    public MigrationGuards(TextFile file) {
        this.file = file;
        formatted = Liquibase.isFormattedSql(file);
        if (file.type() == TextFileType.LIQUIBASE_XML) {
            XmlParser.parse(file.lines()).ifPresent(root -> root.descendants("changeSet").forEach(this::readXml));
        } else if (file.type() == TextFileType.LIQUIBASE_YAML) {
            for (YamlNode document : YamlParser.parse(file.lines()).orElse(List.of())) {
                for (YamlNode item : document.get("databaseChangeLog").items()) {
                    readYaml(item.get("changeSet"));
                }
            }
        }
    }

    public void readXml(XmlElement changeSet) {
        List<XmlElement> preconditions = changeSet.children("preConditions");
        if (!preconditions.isEmpty()) {
            conditionalCreates.add(changeSet.line());
        }
        for (XmlElement change : changeSet.children()) {
            record(change.name(), change.line(), change.attributes().keySet(), change.attribute("validate"));
        }
        if (preconditions.size() == 1) {
            XmlElement pre = preconditions.getFirst();
            if (strict(pre.attribute("onFail")) && strict(pre.attribute("onError"))) {
                xmlChecks(changeSet.line(), pre.children());
            }
        }
    }

    /** Только конъюнкция даёт факт о каждой проверке. OR, NOT и WARN такой гарантии не дают. */
    public void xmlChecks(int line, List<XmlElement> checks) {
        for (XmlElement check : checks) {
            if (check.name().equals("and")) {
                xmlChecks(line, check.children());
            } else if (check.name().equals("sqlCheck") && check.attribute("expectedResult").equals("0")) {
                count(line, check.text());
            } else if (check.name().equals("rowCount") && check.attribute("expectedRows").equals("0")
                    && check.attribute("schemaName").isBlank() && check.attribute("catalogName").isBlank()) {
                remember(emptyChecks, line, check.attribute("tableName"));
            }
        }
    }

    public void readYaml(YamlNode changeSet) {
        YamlNode pre = changeSet.get("preConditions");
        if (pre.exists()) {
            conditionalCreates.add(changeSet.line());
            List<YamlNode> checks = pre.isList() ? pre.items() : List.of(pre);
            if (checks.stream().allMatch(item -> strict(item.get("onFail").text()) && strict(item.get("onError").text()))) {
                yamlChecks(changeSet.line(), checks);
            }
        }
        for (YamlNode action : changeSet.get("changes").items()) {
            action.entries().forEach((name, value) ->
                    record(name, value.line(), value.entries().keySet(), value.get("validate").text()));
        }
    }

    public void yamlChecks(int line, List<YamlNode> checks) {
        for (YamlNode check : checks) {
            YamlNode row = check.get("rowCount");
            if (row.get("expectedRows").text().equals("0") && !row.get("schemaName").exists()
                    && !row.get("catalogName").exists()) {
                remember(emptyChecks, line, row.get("tableName").text());
            }
            YamlNode query = check.get("sqlCheck");
            if (query.get("expectedResult").text().equals("0")) {
                count(line, query.get("sql").text());
            }
            if (check.get("and").isList()) {
                yamlChecks(line, check.get("and").items());
            }
        }
    }

    public boolean strict(String action) {
        return switch (action.strip().toUpperCase(Locale.ROOT)) {
            case "", "HALT", "CONTINUE", "MARK_RAN" -> true;
            default -> false;
        };
    }

    public void count(int line, String sql) {
        Matcher count = COUNT.matcher(sql);
        Matcher missing = MISSING.matcher(sql);
        if (count.matches()) {
            remember(emptyChecks, line, count.group(1));
        } else if (missing.matches()) {
            remember(filledChecks, line, missing.group(1) + "." + missing.group(2));
        }
    }

    public void remember(Map<Integer, Set<String>> target, int line, String name) {
        if (!name.isBlank()) {
            target.computeIfAbsent(line, ignored -> new HashSet<>()).add(name.toLowerCase(Locale.ROOT));
        }
    }

    public void record(String name, int line, Set<String> attributes, String validate) {
        if (!TRANSLATED.contains(name) || attributes.contains("schemaName") || attributes.contains("catalogName")) {
            unknownOperations.add(line);
        }
        if (name.equals("addNotNullConstraint")
                && (attributes.contains("defaultNullValue") || "false".equalsIgnoreCase(validate))) {
            supplied.add(line);
        }
        if (name.equals("createTable") && attributes.contains("ifNotExists")) {
            conditionalCreates.add(line);
        }
    }

    public boolean explicitFill(int line) {
        return supplied.contains(line);
    }

    public boolean conditional(int previous, int line) {
        Integer mark = conditionalCreates.higher(previous);
        return mark != null && mark <= line;
    }

    public boolean invalidated(int previous, int line) {
        Integer event = unknownOperations.ceiling(previous);
        return event != null && event <= line;
    }

    public void readFormatted(int boundary, int firstLine) {
        if (!formatted || boundary == 0 || firstLine <= boundary + 2) {
            return;
        }
        List<String> lines = file.lines();
        boolean header = false;
        for (int index = boundary; index < firstLine - 1; index++) {
            String line = lines.get(index);
            if (line.isBlank()) {
                continue;
            }
            if (!header && PRECONDITIONS.matcher(line).matches()) {
                if (line.toUpperCase(Locale.ROOT).contains("WARN")) {
                    return;
                }
                header = true;
                continue;
            }
            Matcher check = CHECK.matcher(line);
            if (header && check.matches()) {
                count(boundary, check.group(1));
            } else {
                return;
            }
        }
    }

    public Set<String> emptyTables(int boundary) {
        return emptyChecks.getOrDefault(boundary, Set.of());
    }

    public Set<String> filledColumns(int boundary) {
        return filledChecks.getOrDefault(boundary, Set.of());
    }
}
