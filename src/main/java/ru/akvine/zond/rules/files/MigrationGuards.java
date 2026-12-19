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
    private static final Pattern CHECK = Pattern.compile(
            "(?i)^\\s*--\\s*precondition-sql-check\\s+expectedResult:0\\s+(.+)$");
    private static final Pattern START = Pattern.compile("(?i)^\\s*--\\s*changeset\\s+\\S+:\\S+.*");
    private static final Pattern PRECONDITIONS = Pattern.compile("(?i)^\\s*--\\s*preconditions\\b.*");
    private static final Set<String> TRANSLATED = Set.of("createTable", "dropTable", "addColumn", "dropColumn",
            "renameColumn", "renameTable", "addNotNullConstraint", "dropNotNullConstraint", "modifyDataType",
            "addPrimaryKey", "addForeignKeyConstraint", "addUniqueConstraint", "createIndex", "dropIndex",
            "dropForeignKeyConstraint", "dropUniqueConstraint", "update", "delete", "sql", "rollback",
            "preConditions", "comment", "validCheckSum");
    private final TextFile file;
    private final boolean formatted;
    private final Map<Integer, String> emptyChecks = new HashMap<>();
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
        int first = 0;
        for (XmlElement change : changeSet.children()) {
            if (change.name().equals("preConditions") || change.name().equals("comment")) {
                continue;
            }
            if (first == 0) {
                first = change.name().equals("addColumn")
                        ? change.child("column").map(XmlElement::line).orElse(change.line()) : change.line();
            }
            record(change.name(), change.line(), change.attributes().keySet(), change.attribute("validate"));
        }
        if (preconditions.size() != 1 || first == 0) {
            return;
        }
        XmlElement pre = preconditions.getFirst();
        if (pre.children().size() != 1 || "WARN".equalsIgnoreCase(pre.attribute("onFail").strip())
                || "WARN".equalsIgnoreCase(pre.attribute("onError").strip())) {
            return;
        }
        XmlElement check = pre.children().getFirst();
        Matcher matcher = COUNT.matcher(check.text());
        if (check.name().equals("sqlCheck") && check.attribute("expectedResult").equals("0") && matcher.matches()) {
            emptyChecks.put(first, matcher.group(1).toLowerCase(Locale.ROOT));
        }
    }

    public void readYaml(YamlNode changeSet) {
        if (changeSet.get("preConditions").exists()) {
            conditionalCreates.add(changeSet.line());
        }
        for (YamlNode action : changeSet.get("changes").items()) {
            action.entries().forEach((name, value) ->
                    record(name, value.line(), value.entries().keySet(), value.get("validate").text()));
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

    /** Проверка COUNT с WHERE, проверка метаданных или onFail:WARN не доказывают пустоту таблицы. */
    public String checkedTable(int line) {
        if (file.type() != TextFileType.SQL) {
            return emptyChecks.getOrDefault(line, "");
        }
        if (line < 4 || !formatted) {
            return "";
        }
        List<String> lines = file.lines();
        Matcher check = CHECK.matcher(lines.get(line - 2));
        if (!check.matches() || !START.matcher(lines.get(line - 4)).matches()) {
            return "";
        }
        String pre = lines.get(line - 3);
        Matcher count = COUNT.matcher(check.group(1));
        if (!PRECONDITIONS.matcher(pre).matches() || pre.toUpperCase(Locale.ROOT).contains("WARN") || !count.matches()) {
            return "";
        }
        return count.group(1).toLowerCase(Locale.ROOT);
    }
}
