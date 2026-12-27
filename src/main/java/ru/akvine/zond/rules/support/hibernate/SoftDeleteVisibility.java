package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;

import java.util.Locale;
import java.util.Set;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.SqlTokens;

/** Сопоставляет конкретное присвоение с ограничением видимости той же колонки. */
public final class SoftDeleteVisibility {
    private static final Set<String> CLOCKS = Set.of("current_timestamp", "now", "localtimestamp", "current_date");
    private static final Set<String> MARKERS = Set.of("deleted", "removed", "archived", "hidden", "active", "inactive",
            "enabled", "disabled", "visible", "retired", "erased", "tombstone", "deletion", "deactivated");
    private static final Set<String> REMOVED = Set.of("deleted", "removed", "archived", "inactive", "disabled", "retired");

    private SoftDeleteVisibility() {
    }

    public static void inspect(Review scan) {
        HibernateMappings mappings = HibernateMappings.of(scan);
        for (ClassOrInterfaceDeclaration entity : mappings.entities()) {
            Assignment change = change(entity, mappings);
            if (change == null) {
                continue;
            }
            HibernateMappings.hibernate(entity, "SQLRestriction")
                    .or(() -> HibernateMappings.hibernate(entity, "Where"))
                    .ifPresent(annotation -> {
                        String condition = condition(mappings, annotation);
                        if (change.accepted(HibernateSql.parse(condition))) {
                            scan.report(annotation, "Условие чтения в " + entity.getNameAsString()
                                    + " пропускает значение, которое @SQLDelete записывает в " + change.column()
                                    + ". Проверьте направление фильтра до и после удаления.");
                        }
                    });
        }
    }

    public static void restrictions(Review scan) {
        HibernateMappings mappings = HibernateMappings.of(scan);
        scan.context().sources().forEach(file -> {
            for (AnnotationExpr annotation : file.nodesOf(AnnotationExpr.class)) {
                String name = annotation.getName().getIdentifier();
                if (!(name.equals("SQLRestriction") || name.equals("SQLJoinTableRestriction") || name.equals("Where")
                        || name.equals("WhereJoinTable")) || !HibernateMappings.hibernate(annotation)) {
                    continue;
                }
                HibernateSql sql = HibernateSql.parse(condition(mappings, annotation));
                if (!sql.namedParameters().isEmpty() || sql.arity().orElse(0) > 0) {
                    scan.report(annotation, "В @" + name + " параметры не связываются при чтении."
                            + " Передайте постоянное условие или объявите параметризованный @Filter.");
                }
            }
        });
    }

    public static void duplicateColumns(Review scan) {
        HibernateMappings mappings = HibernateMappings.of(scan);
        for (ClassOrInterfaceDeclaration type : mappings.entities()) {
            AnnotationExpr soft = HibernateMappings.hibernate(type, "SoftDelete").orElse(null);
            if (soft == null) {
                continue;
            }
            String strategy = Queries.member(soft, "strategy").map(Object::toString).orElse("DELETED");
            String column = mappings.stringOr(soft, "columnName", switch (strategy.substring(strategy.lastIndexOf('.') + 1)) {
                case "DELETED" -> "deleted";
                case "ACTIVE" -> "active";
                default -> "";
            });
            if (column.isBlank()) {
                continue;
            }
            for (EntityMapping.MappedField field : EntityMapping.fields(type, mappings.classes())) {
                if (!HibernateMappings.normalize(column).equals(HibernateMappings.normalize(field.column()))) {
                    continue;
                }
                AnnotationExpr mapping = field.mapping().orElse(null);
                if (mapping != null && (Queries.member(mapping, "table").isPresent()
                        || HibernateMappings.flag(mapping, "insertable", false)
                        && HibernateMappings.flag(mapping, "updatable", false))) {
                    continue;
                }
                scan.report(field.variable(), "Колонкой " + column + " уже управляет @SoftDelete."
                        + " Для отображения флага только для чтения нужны insertable = false и updatable = false.");
            }
        }
    }

    private static String condition(HibernateMappings mappings, AnnotationExpr annotation) {
        String key = annotation.getName().getIdentifier().startsWith("Where") ? "clause" : "value";
        return mappings.member(annotation, key).orElse("");
    }

    public static Assignment change(ClassOrInterfaceDeclaration type, HibernateMappings mappings) {
        HibernateSql sql = HibernateMappings.hibernate(type, "SQLDelete")
                .flatMap(annotation -> mappings.member(annotation, "sql")).map(HibernateSql::parse).orElse(null);
        if (sql == null || !sql.tokens().singleStatement() || !sql.tokens().is(0, "update")) {
            return null;
        }
        SqlTokens tokens = sql.tokens();
        int set = tokens.find(1, 0, "set");
        int end = tokens.find(1, 0, "where");
        if (set < 0 || end <= set) {
            return null;
        }
        for (int first = set + 1; first < end; ) {
            int next = tokens.find(first, 0, ",");
            next = next < 0 || next > end ? end : next;
            int column = tokens.qualifiedNameEnd(first);
            if (tokens.identifier(column) && tokens.is(column + 1, "=")) {
                Value value = value(sql, column + 2, next);
                if (value != null && marker(tokens.name(column), value)) {
                    return new Assignment(tokens.name(column), value);
                }
            }
            first = next + 1;
        }
        return null;
    }

    private static boolean marker(String name, Value value) {
        String base = name.replaceFirst("^is_?", "").replaceFirst("_?(?:at|on|flag|date|time|ts|by)$", "");
        return MARKERS.contains(base) || REMOVED.contains(value.text().toLowerCase(Locale.ROOT));
    }

    public record Assignment(String column, Value written) {
        public boolean accepted(HibernateSql sql) {
            SqlTokens t = sql.tokens();
            int start = 0;
            int end = t.size();
            while (t.is(start, "(") && t.close(start) == end - 1) {
                start++;
                end--;
            }
            boolean negate = t.is(start, "not");
            int key = t.qualifiedNameEnd(start + (negate ? 1 : 0));
            if (!t.identifier(key) || !column.equals(t.name(key))) {
                return false;
            }
            if (key + 1 == end) {
                return written.equals(new Value("boolean", Boolean.toString(!negate)));
            }
            if (negate) {
                return false;
            }
            int op = key + 1;
            if (t.is(op, "is")) {
                boolean negative = t.is(op + 1, "not");
                int test = op + (negative ? 2 : 1);
                if (test + 1 == end && t.is(test, "null")) {
                    return written.kind().equals("null") != negative;
                }
            }
            Value required = value(sql, op + 1, end);
            if (required == null || !required.kind().equals(written.kind()) || written.kind().equals("clock")
                    || written.kind().equals("null")) {
                return false;
            }
            return switch (t.symbol(op)) {
                case "=", "is" -> required.equals(written);
                case "<>", "!=" -> !required.text().trim().equalsIgnoreCase(written.text().trim());
                default -> false;
            };
        }
    }

    public record Value(String kind, String text) {
    }

    private static Value value(HibernateSql sql, int first, int end) {
        SqlTokens t = sql.tokens();
        if (CLOCKS.contains(t.symbol(first)) && (end == first + 1
                || end == first + 3 && t.is(first + 1, "(") && t.is(first + 2, ")"))) {
            return new Value("clock", "current");
        }
        if (end != first + 1) {
            return null;
        }
        if (sql.original(first) == '\'') {
            int begin = t.tokens().get(first).start();
            int stop = SqlLexer.quotedEnd(sql.source(), begin, '\'');
            return stop > begin ? new Value("string", sql.source().substring(begin + 1, stop - 1)) : null;
        }
        return switch (t.symbol(first)) {
            case "true", "false" -> new Value("boolean", t.symbol(first));
            case "null" -> new Value("null", "");
            case "0", "1" -> new Value("number", t.symbol(first));
            default -> null;
        };
    }
}
