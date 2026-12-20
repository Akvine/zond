package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Проверяет типы только для известных выражений и только если исключены все перегрузки. */
public final class JpqlProjectionTypes {
    private static final Set<String> NUMBERS = Set.of(
            "Byte", "Short", "Integer", "Long", "Float", "Double", "BigInteger", "BigDecimal");
    private static final Set<String> KNOWN = Set.of(
            "Boolean", "Character", "String", "UUID", "LocalDate", "LocalDateTime", "LocalTime",
            "Instant", "OffsetDateTime", "ZonedDateTime", "OffsetTime");
    private static final Map<String, String> BOXED = Map.of(
            "int", "Integer", "long", "Long", "short", "Short", "byte", "Byte",
            "float", "Float", "double", "Double", "char", "Character", "boolean", "Boolean");

    private final String query;
    private final SqlTokens sql;
    private final ProjectClasses classes;
    private final String root;
    private final ClassOrInterfaceDeclaration entity;

    public JpqlProjectionTypes(String query, SqlTokens sql, ProjectClasses classes) {
        this.query = query;
        this.sql = sql;
        this.classes = classes;
        int from = sql.find(sql.command(), 0, "from");
        int last = from < 0 ? -1 : sql.qualifiedNameEnd(from + 1);
        int alias = sql.is(last + 1, "as") ? last + 2 : last + 1;
        root = last >= 0 && sql.identifier(alias) ? sql.name(alias) : "";
        entity = last < 0 ? null : classes.find(text(last)).filter(type -> Annotations.has(type, "Entity"))
                .filter(type -> Annotations.find(type, "Entity").flatMap(annotation -> EntityMapping.member(annotation, "name"))
                        .map(text(last)::equals).orElse(true)).orElse(null);
    }

    public Optional<String> mismatch(TypeDeclaration<?> dto, int open, int close) {
        List<String> supplied = new ArrayList<>();
        int start = open + 1;
        for (int i = start; i <= close; i++) {
            if (i == close || sql.depth(i) == sql.depth(open) + 1 && sql.is(i, ",")) {
                supplied.add(argument(start, i));
                start = i + 1;
            }
        }
        List<List<Parameter>> signatures = new ArrayList<>();
        if (dto instanceof RecordDeclaration record) {
            signatures.add(record.getParameters());
        }
        for (ConstructorDeclaration constructor : dto.getConstructors()) {
            signatures.add(constructor.getParameters());
        }
        List<String> reasons = new ArrayList<>();
        for (List<Parameter> parameters : signatures) {
            if (parameters.size() != supplied.size()) {
                continue;
            }
            String conflict = "";
            for (int i = 0; i < parameters.size(); i++) {
                String actual = supplied.get(i);
                String expected = LocalTypes.typeName(parameters.get(i).getType());
                if (incompatible(actual, expected)) {
                    conflict = "аргумент " + (i + 1) + " имеет тип " + actual + ", ожидается " + expected;
                    break;
                }
            }
            if (conflict.isEmpty()) {
                return Optional.empty();
            }
            if (reasons.size() < 3 && !reasons.contains(conflict)) {
                reasons.add(conflict);
            }
        }
        return reasons.isEmpty() ? Optional.empty() : Optional.of(String.join(". Для другой перегрузки ", reasons));
    }

    private boolean incompatible(String actual, String expected) {
        if (actual.equals("null")) {
            return BOXED.containsKey(expected);
        }
        String from = BOXED.getOrDefault(actual, actual);
        String to = BOXED.getOrDefault(expected, expected);
        if (from.equals(to) || NUMBERS.contains(from) && NUMBERS.contains(to)) {
            return false;
        }
        return (NUMBERS.contains(from) || KNOWN.contains(from)) && (NUMBERS.contains(to) || KNOWN.contains(to));
    }

    private String argument(int start, int end) {
        if (start >= end) {
            return "";
        }
        if (end == start + 1) {
            return switch (sql.symbol(start)) {
                case "?" -> text(start).equals("'") ? "String" : "";
                case "true", "false" -> "Boolean";
                case "null" -> "null";
                default -> sql.symbol(start).matches("[0-9]+[lL]?") ? "Long" : "";
            };
        }
        if (sql.close(start + 1) == end - 1 && end - start >= 3) {
            return switch (sql.symbol(start)) {
                case "count" -> "Long";
                case "avg" -> "Double";
                case "concat", "upper", "lower", "trim", "substring" -> "String";
                case "length", "size", "locate" -> "Integer";
                case "min", "max" -> property(start + 2, end - 1);
                default -> "";
            };
        }
        return property(start, end);
    }

    private String property(int start, int end) {
        if (entity == null || root.isEmpty() || !sql.name(start).equals(root) || end - start < 3) {
            return "";
        }
        ClassOrInterfaceDeclaration owner = entity;
        for (int i = start + 1; i < end; i += 2) {
            if (!sql.is(i, ".") || i + 1 >= end || owner == null) {
                return "";
            }
            ProjectClasses.FieldType field = classes.properties(owner).types().get(text(i + 1));
            if (field == null) {
                return "";
            }
            if (i + 2 == end) {
                return field.name();
            }
            owner = classes.find(field.name()).orElse(null);
        }
        return "";
    }

    private String text(int index) {
        SqlTokens.Token token = sql.tokens().get(index);
        return query.substring(token.start(), token.end());
    }
}
