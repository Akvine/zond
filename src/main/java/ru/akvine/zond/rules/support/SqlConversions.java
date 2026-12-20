package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Отдельно различаем несовместимые семейства и допустимые, но теряющие точность преобразования. */
public final class SqlConversions {
    private static final Set<String> NUMBERS = Set.of(
            "int", "Integer", "long", "Long", "double", "Double", "float", "Float",
            "byte", "Byte", "short", "Short", "Number", "BigInteger", "BigDecimal");
    private static final Set<String> INTEGERS = Set.of(
            "int", "Integer", "long", "Long", "byte", "Byte", "short", "Short", "BigInteger");
    private static final Set<String> DECIMAL = Set.of("decimal", "numeric", "number", "money", "smallmoney");
    private static final Set<String> NUMERIC_SQL = Set.of(
            "int", "integer", "int2", "int4", "int8", "bigint", "smallint", "tinyint",
            "float", "real", "double", "serial", "bigserial", "smallserial");
    private static final Set<String> DATE_TYPES = Set.of("LocalDate", "LocalDateTime", "LocalTime", "Instant",
            "OffsetDateTime", "OffsetTime", "ZonedDateTime", "Date", "Time", "Timestamp", "Calendar");
    private static final Set<String> TEMPORAL_SQL = Set.of(
            "date", "datetime", "datetime2", "time", "timestamp", "timestamptz", "timetz", "datetimeoffset");
    private static final Set<String> LOCAL = Set.of("LocalDate", "LocalDateTime", "LocalTime", "Date", "Time");
    private static final Pattern SCALE = Pattern.compile("\\(\\s*\\d+\\s*,\\s*([1-9][0-9]*)\\s*\\)");

    private SqlConversions() {
    }

    public enum Risk {
        INCOMPATIBLE, PRECISION, TIME_ZONE, TRUNCATED_TIME
    }

    public static String getterType(MethodCallExpr getter) {
        String name = getter.getNameAsString();
        if (name.equals("getObject") && getter.getArguments().size() == 2 && getter.getArgument(1).isClassExpr()) {
            return LocalTypes.typeName(getter.getArgument(1).asClassExpr().getType());
        }
        if (name.equals("getInt")) {
            return "Integer";
        }
        if (name.equals("getTimestamp") && getter.getParentNode().orElse(null) instanceof MethodCallExpr use
                && use.getNameAsString().equals("toLocalDateTime")) {
            return "LocalDateTime";
        }
        if (name.equals("getBigDecimal") && getter.getParentNode().orElse(null) instanceof MethodCallExpr use) {
            return switch (use.getNameAsString()) {
                case "doubleValue" -> "double";
                case "floatValue" -> "float";
                case "intValue" -> "int";
                case "longValue" -> "long";
                case "toBigInteger" -> "BigInteger";
                default -> "BigDecimal";
            };
        }
        return name.startsWith("get") ? name.substring(3) : "";
    }

    public static Optional<Risk> risk(String column, String target) {
        if (column.isBlank() || target.isBlank() || column.contains("[") || column.contains("[]")) {
            return Optional.empty();
        }
        String type = column.trim().toLowerCase(Locale.ROOT);
        String base = type.split("[\\s(]", 2)[0];
        if ((DECIMAL.contains(base) || NUMERIC_SQL.contains(base)) && DATE_TYPES.contains(target)
                || TEMPORAL_SQL.contains(base) && NUMBERS.contains(target)
                || base.equals("uuid") && (NUMBERS.contains(target) || DATE_TYPES.contains(target))
                || (TEMPORAL_SQL.contains(base) || NUMERIC_SQL.contains(base)) && target.equals("UUID")) {
            return Optional.of(Risk.INCOMPATIBLE);
        }
        if (DECIMAL.contains(base)) {
            Matcher scale = SCALE.matcher(type);
            boolean fraction = scale.find() || type.contains("money");
            boolean binary = target.equals("Double") || target.equals("double")
                    || target.equals("Float") || target.equals("float");
            if (fraction && (binary || INTEGERS.contains(target))) {
                return Optional.of(Risk.PRECISION);
            }
        }
        boolean zoned = base.equals("timestamptz") || base.equals("timetz") || base.equals("datetimeoffset")
                || type.contains("with time zone") || type.contains("with local time zone");
        if (zoned && LOCAL.contains(target)) {
            return Optional.of(Risk.TIME_ZONE);
        }
        if (TEMPORAL_SQL.contains(base) && !base.equals("date") && !base.equals("time") && !base.equals("timetz")
                && (target.equals("LocalDate") || target.equals("LocalTime") || target.equals("Time"))) {
            return Optional.of(Risk.TRUNCATED_TIME);
        }
        return Optional.empty();
    }

    public static String detail(Risk risk, String sql, String javaType) {
        String message = switch (risk) {
            case INCOMPATIBLE -> "несовместимые типы при чтении";
            case PRECISION -> "возможна потеря дробной части или точности. Проверьте чтение через BigDecimal";
            case TIME_ZONE -> "теряется информация о смещении. Укажите целевой часовой пояс явно";
            case TRUNCATED_TIME -> "сохраняется лишь часть даты и времени";
        };
        return sql + " → " + javaType + ", " + message;
    }
}
