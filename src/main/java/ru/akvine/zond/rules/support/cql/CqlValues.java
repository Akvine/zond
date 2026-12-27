package ru.akvine.zond.rules.support.cql;

import ru.akvine.zond.rules.support.cql.CqlChecks.Kind;
import ru.akvine.zond.rules.support.cql.CqlChecks.Sink;

import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Проверяет только однозначные литералы. Значения маркеров и результаты функций остаются неизвестными. */
public final class CqlValues {
    private static final Set<String> STRING_TYPES = Set.of("text", "ascii", "varchar", "inet", "date", "time", "timestamp");
    private static final Set<String> INTEGER_TYPES = Set.of("tinyint", "smallint", "int", "bigint", "varint",
            "counter", "decimal", "float", "double", "date", "time", "timestamp", "duration");
    private static final Set<String> REAL_TYPES = Set.of("decimal", "float", "double");
    private static final Set<String> BOUNDED = Set.of("tinyint", "smallint", "int", "bigint", "counter",
            "time", "date", "timestamp");
    private static final Pattern EXPONENT = Pattern.compile("[0-9]++e[0-9]++");
    private static final Pattern HEX = Pattern.compile("0x[0-9a-f]*+");

    private CqlValues() {
    }

    public static boolean check(CqlTokens value, CqlType type, Sink sink) {
        return check(value, type, sink, 0);
    }

    private static boolean check(CqlTokens value, CqlType type, Sink sink, int depth) {
        if (depth > 32 || value.size() == 0 || value.binding() || type.name().isEmpty()) {
            return true;
        }
        if (value.is(0, "null")) {
            if (depth > 0) {
                sink.report(Kind.NULL_MEMBER, "Внутри коллекции Cassandra нельзя хранить null.");
                return false;
            }
            return true;
        }
        boolean braces = value.is(0, "{");
        boolean square = value.is(0, "[");
        if (braces || square) {
            if (value.close(0) != value.size() - 1) {
                return true;
            }
            CqlTokens body = value.inside();
            boolean map = braces && body.find(0, ":") >= 0;
            if (square && !type.name().equals("list") || braces && (type.name().equals("list")
                    || !type.collection() || body.size() > 0 && map != type.name().equals("map"))) {
                sink.report(Kind.COLLECTION, "Литерал списка, множества или словаря не соответствует типу колонки CQL.");
                return false;
            }
            for (CqlTokens item : body.split(",")) {
                if (map) {
                    int split = item.find(0, ":");
                    if (!check(item.range(0, split), type.part(0), sink, depth + 1)
                            || !check(item.after(split), type.part(1), sink, depth + 1)) {
                        return false;
                    }
                } else if (!check(item, type.part(0), sink, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        if (wrongScalar(value, type)) {
            sink.report(Kind.LITERAL, "Тип литерала не соответствует типу колонки, ключа или компонента коллекции CQL.");
            return false;
        }
        return true;
    }

    private static boolean wrongScalar(CqlTokens value, CqlType type) {
        String name = type.name();
        if (value.size() == 1 && value.get(0).literal()) {
            return !STRING_TYPES.contains(name);
        }
        if (value.size() == 1 && (value.is(0, "true") || value.is(0, "false"))) {
            return !name.equals("boolean");
        }
        if (value.uuid()) {
            return !name.equals("uuid") && !(name.equals("timeuuid") && value.symbol(4).startsWith("1"));
        }
        int first = value.is(0, "-") || value.is(0, "+") ? 1 : 0;
        String token = value.symbol(first);
        if (value.size() == first + 1 && HEX.matcher(token).matches()) {
            // Cassandra 5.0 допускает HEX для ByteType (tinyint) при подготовке запроса.
            return !name.equals("blob") && !name.equals("tinyint") || token.length() % 2 != 0;
        }
        if (decimal(value, first)) {
            return !REAL_TYPES.contains(name);
        }
        if (value.size() != first + 1 || !digits(token)) {
            return false;
        }
        if (!INTEGER_TYPES.contains(name)) {
            return true;
        }
        if (!BOUNDED.contains(name)) {
            return false;
        }
        Long number = value.integer();
        if (number == null) {
            return true;
        }
        return switch (name) {
            case "time" -> number < 0 || number >= TimeUnit.DAYS.toNanos(1);
            case "date" -> number < 0 || number > Integer.toUnsignedLong(-1);
            case "tinyint" -> number < Byte.MIN_VALUE || number > Byte.MAX_VALUE;
            case "smallint" -> number < Short.MIN_VALUE || number > Short.MAX_VALUE;
            case "int" -> number < Integer.MIN_VALUE || number > Integer.MAX_VALUE;
            default -> false;
        };
    }

    private static boolean decimal(CqlTokens value, int first) {
        if (value.size() == first + 1) {
            return EXPONENT.matcher(value.symbol(first)).matches();
        }
        if (!digits(value.symbol(first))) {
            return false;
        }
        return value.size() == first + 3 && value.is(first + 1, ".")
                && (digits(value.symbol(first + 2)) || EXPONENT.matcher(value.symbol(first + 2)).matches());
    }

    private static boolean digits(String token) {
        return !token.isEmpty() && token.chars().allMatch(Character::isDigit);
    }
}
