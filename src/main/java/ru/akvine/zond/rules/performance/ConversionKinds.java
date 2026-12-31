package ru.akvine.zond.rules.performance;

import java.util.Map;
import java.util.Set;

/** Общие для сортировки и повторных вычислений преобразования стандартных типов. */
public final class ConversionKinds {
    private static final Set<String> DATES = Set.of("LocalDate", "LocalDateTime", "LocalTime", "OffsetDateTime",
            "OffsetTime", "ZonedDateTime", "Instant", "Year", "YearMonth", "MonthDay", "Period", "Duration");
    public static final Map<String, String> PARSERS = Map.of(
            "parseInt", "Integer", "parseLong", "Long", "parseDouble", "Double", "parseFloat", "Float",
            "parseByte", "Byte", "parseShort", "Short", "parseUnsignedInt", "Integer", "parseUnsignedLong", "Long");

    private ConversionKinds() {
    }

    public static String owner(String type, String name) {
        if (name.equals("parse") && DATES.contains(type)) {
            return "java.time." + type;
        }
        if (name.equals("new") && (type.equals("BigDecimal") || type.equals("BigInteger"))) {
            return "java.math." + type;
        }
        if (name.equals("fromString") && type.equals("UUID")) {
            return "java.util.UUID";
        }
        if (name.equals("compile") && type.equals("Pattern")) {
            return "java.util.regex.Pattern";
        }
        if (type.equals(PARSERS.get(name)) || name.equals("valueOf") && PARSERS.containsValue(type)) {
            return "java.lang." + type;
        }
        return null;
    }

    public static String label(String owner, String name) {
        String type = owner.substring(owner.lastIndexOf('.') + 1);
        return name.equals("new") ? "new " + type : type + "." + name;
    }
}
