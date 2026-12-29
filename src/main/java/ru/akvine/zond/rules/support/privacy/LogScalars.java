package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.LibraryTypes;

import java.util.Set;

/** Типы с однострочным представлением. Символ char сам может быть переводом строки. */
public final class LogScalars {
    private static final Set<String> PRIMITIVES = Set.of("int", "long", "short", "byte", "boolean", "double", "float");

    private LogScalars() {
    }

    public static String owner(String name) {
        return switch (name) {
            case "Long", "Integer", "Byte", "Short", "Double", "Float", "Boolean" -> "java.lang." + name;
            case "BigInteger", "BigDecimal" -> "java.math." + name;
            case "UUID", "Date", "OptionalInt", "OptionalLong", "OptionalDouble" -> "java.util." + name;
            case "LocalDate", "LocalDateTime", "LocalTime", "OffsetTime", "ZonedDateTime", "Instant",
                    "Duration", "Period", "OffsetDateTime", "Year", "YearMonth", "MonthDay" -> "java.time." + name;
            case "Timestamp", "Time" -> "java.sql." + name;
            default -> null;
        };
    }

    public static boolean safe(Expression expression, String name) {
        if (PRIMITIVES.contains(name)) {
            return true;
        }
        String owner = owner(name);
        return owner != null && (LibraryTypes.compatible(expression, name, owner)
                || name.equals("Date") && LibraryTypes.compatible(expression, name, "java.sql.Date"));
    }

    public static boolean safe(Type type) {
        if (type.isPrimitiveType()) {
            return PRIMITIVES.contains(type.asString());
        }
        if (!(type instanceof ClassOrInterfaceType named)) {
            return false;
        }
        String name = named.getNameAsString();
        String owner = owner(name);
        return owner != null && (LibraryTypes.compatible(type, owner)
                || name.equals("Date") && LibraryTypes.compatible(type, "java.sql.Date"));
    }
}
