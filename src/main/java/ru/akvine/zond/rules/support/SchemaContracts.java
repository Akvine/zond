package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import java.util.regex.*;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.DbSchema.Table;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.files.SqlStatements.Statement;

/** Проверяем только явные имена колонок одного источника. JPQL и непрозрачный DDL пропускаются. */
public final class SchemaContracts {
    public enum Kind {
        UNKNOWN_SQL_COLUMN,
        OBSOLETE_SQL_COLUMN
    }

    private static final String ID = "[a-zA-Z_][a-zA-Z_0-9$]*";
    private static final Pattern SELECT = Pattern.compile("(?is)^select\\s+(?:distinct\\s+)?([^;]+?)\\s+from\\s+(" + ID
            + ")(?:\\s+(?:as\\s+)?(" + ID + "))?(?:\\s+.*)?$");
    private static final Pattern UPDATE =
            Pattern.compile("(?is)^update\\s+(" + ID + ")\\s+set\\s+(.+?)(?:\\s+where\\b.*)?$");
    private static final Pattern INSERT =
            Pattern.compile("(?is)^insert\\s+into\\s+(" + ID + ")\\s*\\(([^()]+)\\)\\s*values\\s*\\(.+$");
    private static final Pattern COLUMN =
            Pattern.compile("(?i)^(?:(" + ID + ")\\.)?(" + ID + ")(?:\\s+as\\s+" + ID + ")?$");
    private static final Pattern COMPLEX =
            Pattern.compile("(?i)\\b(join|union|intersect|except|with|returning)\\b|\\$\\{|;|--|/\\*");
    private static final Pattern MORE_TABLES =
            Pattern.compile("(?i)\\bfrom\\s+" + ID + "(?:\\s+(?:as\\s+)?" + ID + ")?\\s*,");

    private record Query(String table, String alias, List<String> fields) {}

    private record Change(String table, String column) {}

    private SchemaContracts() {}

    public static void inspect(Review scan, Kind kind) {
        DbSchema schema = DbSchema.of(scan.context());
        if (schema.isEmpty()) {
            return;
        }
        Map<Change, String> removed = new HashMap<>();
        for (TextFile file : DbSchema.migrations(scan.context())) {
            for (Statement s : SqlStatements.of(file)) {
                for (DbSchema.Change change : DbSchema.changes(s.text())) {
                    Change key = new Change(change.table(), change.column());
                    switch (change.kind()) {
                        case DROP_COLUMN -> removed.put(key, "колонка удалена");
                        case RENAME_COLUMN -> removed.put(key, "новое имя " + change.value());
                        case ADD_COLUMN -> removed.remove(key);
                        case DROP_TABLE, CREATE_TABLE -> removed.keySet().removeIf(k -> k.table.equals(change.table()));
                        default -> {}
                    }
                }
            }
        }
        for (QueryTexts.QueryText text : QueryTexts.of(scan.context())) {
            Node node = text.node().orElse(null);
            if (node != null && !nativeSql(node)) {
                continue;
            }
            String sql = text.text();
            if (node == null) {
                sql = sql.strip()
                        .replaceFirst("(?is)^<(select|insert|update)\\b[^>]*>", "")
                        .replaceFirst("(?is)</(select|insert|update)>$", "");
                if (sql.contains("<")) {
                    continue;
                }
            }
            SchemaContracts.Query query = parse(sql);
            if (query == null) {
                continue;
            }
            Table table = (node == null ? schema : schema.visibleFrom(node))
                    .find(query.table)
                    .orElse(null);
            if (table == null || table.isOpaque() || table.isAmbiguous()) {
                continue;
            }
            Set<String> missing = new LinkedHashSet<>();
            for (String field : query.fields) {
                if (table.find(field).isPresent()) {
                    continue;
                }
                String change = removed.get(new Change(table.name(), field));
                if ((change != null) == (kind == Kind.OBSOLETE_SQL_COLUMN)) {
                    missing.add(table.name() + "." + field + (change == null ? "" : " (" + change + ")"));
                }
            }
            if (!missing.isEmpty()) {
                scan.report(text.file(), text.line(), String.join(", ", missing));
            }
        }
    }

    private static boolean nativeSql(Node n) {
        AnnotationExpr annotation = n.findAncestor(AnnotationExpr.class).orElse(null);
        if (annotation != null) {
            return switch (annotation.getName().getIdentifier()) {
                case "NamedNativeQuery", "NativeQuery", "Select", "Update", "Insert" -> true;
                case "Query" -> "true".equals(member(annotation, "nativeQuery"));
                default -> false;
            };
        }
        MethodCallExpr call = n.findAncestor(MethodCallExpr.class).orElse(null);
        if (call == null) {
            return false;
        }
        return named(call, "createNativeQuery", "prepareStatement")
                || named(
                                call,
                                "query",
                                "queryForList",
                                "queryForObject",
                                "update",
                                "batchUpdate",
                                "execute",
                                "executeQuery",
                                "executeUpdate")
                        && (receiverType(call).endsWith("JdbcTemplate")
                                || receiverType(call).equals("Statement")
                                || receiverType(call).equals("JdbcOperations"));
    }

    private static Query parse(String text) {
        String sql = text.strip().replaceFirst(";$", "").strip();
        if (sql.length() > 16000
                || COMPLEX.matcher(sql).find()
                || MORE_TABLES.matcher(sql).find()) {
            return null;
        }
        Matcher select = SELECT.matcher(sql);
        Matcher update = UPDATE.matcher(sql);
        Matcher insert = INSERT.matcher(sql);
        String table, alias = "", columns;
        boolean assignment = false;
        if (select.matches()) {
            table = select.group(2);
            alias = select.group(3);
            columns = select.group(1);
            if (columns.contains("(") || columns.contains("'")) {
                return null;
            }
        } else if (update.matches()) {
            table = update.group(1);
            columns = update.group(2);
            if (columns.contains("(") || columns.contains("'")) {
                return null;
            }
            assignment = true;
        } else if (insert.matches()) {
            table = insert.group(1);
            columns = insert.group(2);
        } else {
            return null;
        }
        List<String> fields = new ArrayList<>();
        for (String part : columns.split(",")) {
            if (assignment) {
                if (!part.contains("=")) {
                    return null;
                }
                part = part.substring(0, part.indexOf('='));
            }
            Matcher m = COLUMN.matcher(part.strip());
            if (!m.matches()
                    || m.group(1) != null
                            && !m.group(1).equalsIgnoreCase(alias)
                            && !m.group(1).equalsIgnoreCase(table)) {
                continue;
            }
            String name = DbSchema.name(m.group(2));
            if (!Set.of("null", "current_date", "current_timestamp", "true", "false", "rownum")
                    .contains(name)) {
                fields.add(name);
            }
        }
        return new Query(DbSchema.name(table), alias, fields);
    }
}
