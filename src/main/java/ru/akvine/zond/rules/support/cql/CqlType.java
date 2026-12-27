package ru.akvine.zond.rules.support.cql;

import ru.akvine.zond.rules.support.cql.CqlChecks.Kind;
import ru.akvine.zond.rules.support.cql.CqlChecks.Sink;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Тип колонки CQL. Tuple и содержимое frozen хранятся как единое значение. */
public record CqlType(String name, List<CqlType> arguments, boolean frozen) {
    private static final Set<String> COLLECTION = Set.of("list", "map", "set");
    private static final Set<String> SCALAR = Set.of("ascii", "bigint", "blob", "boolean", "counter", "date",
            "decimal", "double", "duration", "float", "inet", "int", "smallint", "text", "time", "timestamp",
            "timeuuid", "tinyint", "uuid", "varchar", "varint");
    private static final int MAX_DEPTH = 32;
    public static final CqlType UNKNOWN = new CqlType("", List.of(), false);
    public static final CqlType INT = new CqlType("int", List.of(), false);

    public static CqlType parse(CqlTokens declaration, Sink sink) {
        return parse(declaration, false, 0, sink);
    }

    private static CqlType parse(CqlTokens tokens, boolean frozen, int depth, Sink sink) {
        if (depth >= MAX_DEPTH || tokens.size() == 0) {
            return UNKNOWN;
        }
        String name = tokens.symbol(0);
        if (!tokens.is(1, "<")) {
            if (COLLECTION.contains(name)) {
                sink.report(Kind.TYPE_ARGUMENTS, "Укажите тип элементов list или set либо типы ключа и значения map.");
                return UNKNOWN;
            }
            return SCALAR.contains(name) ? new CqlType(name, List.of(), frozen) : UNKNOWN;
        }
        if (!tokens.is(tokens.size() - 1, ">")) {
            return UNKNOWN;
        }
        List<CqlTokens> parts = tokens.range(2, tokens.size() - 1).typeParts();
        if (name.equals("frozen")) {
            if (parts.size() != 1 || SCALAR.contains(parts.get(0).symbol(0))) {
                sink.report(Kind.FROZEN, "frozen применим к коллекции, кортежу или пользовательскому типу.");
                return UNKNOWN;
            }
            return parse(parts.get(0), true, depth + 1, sink);
        }
        if (!COLLECTION.contains(name) && !name.equals("tuple")) {
            return UNKNOWN;
        }
        if (COLLECTION.contains(name) && parts.size() != (name.equals("map") ? 2 : 1)) {
            sink.report(Kind.TYPE_ARGUMENTS, "Указано неверное число параметров типа коллекции CQL.");
            return UNKNOWN;
        }
        boolean atomic = frozen || name.equals("tuple");
        List<CqlType> arguments = new ArrayList<>();
        for (CqlTokens part : parts) {
            CqlType member = parse(part, atomic, depth + 1, sink);
            if (member.collection() && !member.frozen()) {
                sink.report(Kind.FROZEN, "Вложенная коллекция должна быть заморожена. Проверьте границы frozen<...>.");
            }
            if (member.counter() || member.hasDuration() && (name.equals("set")
                    || name.equals("map") && arguments.isEmpty())) {
                sink.report(Kind.ELEMENT_TYPE, "В коллекциях и кортежах не допускаются счётчики. "
                        + "Тип duration нельзя использовать в элементах set или ключах map.");
            }
            arguments.add(member);
        }
        return new CqlType(name, List.copyOf(arguments), atomic);
    }

    public CqlType part(int index) {
        return index >= 0 && index < arguments.size() ? arguments.get(index) : UNKNOWN;
    }

    public boolean collection() {
        return COLLECTION.contains(name);
    }

    public boolean counter() {
        return name.equals("counter");
    }

    public boolean hasDuration() {
        return name.equals("duration") || arguments.stream().anyMatch(CqlType::hasDuration);
    }

    public boolean invalidKey() {
        return collection() && !frozen || counter() || hasDuration();
    }
}
