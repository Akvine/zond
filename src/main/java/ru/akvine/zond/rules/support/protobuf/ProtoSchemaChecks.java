package ru.akvine.zond.rules.support.protobuf;

import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.protobuf.ProtoDocument.Member;
import ru.akvine.zond.rules.support.protobuf.ProtoDocument.Schema;

import java.util.HashMap;
import java.util.Map;

/** Проверки внутри одного объявления. Соседние и вложенные сообщения получают независимые наборы тегов. */
public final class ProtoSchemaChecks {
    public enum Kind {
        TAG, DUPLICATE, RESERVED, ENUM_ZERO
    }

    private static final long LAST_TAG = 536_870_911;
    private static final long RESERVED_START = 19_000;
    private static final long RESERVED_END = 19_999;

    private ProtoSchemaChecks() {
    }

    public static void inspect(Review scan, Kind kind) {
        for (ProtoDocument document : ProtoIndex.files(scan.context())) {
            for (Schema schema : document.schemas()) {
                switch (kind) {
                    case TAG -> tags(scan, document, schema);
                    case DUPLICATE -> duplicates(scan, document, schema);
                    case RESERVED -> reservations(scan, document, schema);
                    case ENUM_ZERO -> zero(scan, document, schema);
                }
            }
        }
    }

    private static void tags(Review scan, ProtoDocument document, Schema schema) {
        if (schema.enumeration()) {
            return;
        }
        for (Member field : schema.members()) {
            long tag = field.number();
            if (tag < 1 || tag > LAST_TAG || tag >= RESERVED_START && tag <= RESERVED_END) {
                scan.report(document.file(), field.line(), schema.name() + "." + field.name()
                        + " использует номер " + tag + ". Допустимы 1–18999 и 20000–536870911");
            }
        }
    }

    private static void duplicates(Review scan, ProtoDocument document, Schema schema) {
        Map<String, Integer> names = new HashMap<>();
        Map<Long, Integer> numbers = new HashMap<>();
        for (Member field : schema.members()) {
            Integer name = names.putIfAbsent(field.name(), field.line());
            Integer number = numbers.putIfAbsent(field.number(), field.line());
            if (name != null) {
                scan.report(document.file(), field.line(), schema.name() + "." + field.name()
                        + " уже объявлено в строке " + name);
            } else if (number != null && !(schema.enumeration() && schema.allowAlias())) {
                scan.report(document.file(), field.line(), "В " + schema.name() + " номер " + field.number()
                        + " уже занят в строке " + number + ". У " + field.name() + " должен быть свободный номер");
            }
        }
    }

    private static void reservations(Review scan, ProtoDocument document, Schema schema) {
        if (schema.names().isEmpty() && schema.ranges().isEmpty()) {
            return;
        }
        for (Member field : schema.members()) {
            boolean number = schema.reserved(field.number());
            if (number || schema.names().contains(field.name())) {
                String conflict = number ? "номер " + field.number() : "имя " + field.name();
                scan.report(document.file(), field.line(), schema.name() + "." + field.name()
                        + " нарушает reserved. Конфликтует " + conflict);
            }
        }
    }

    private static void zero(Review scan, ProtoDocument document, Schema schema) {
        if (!schema.enumeration() || !document.syntax().equals("proto3")) {
            return;
        }
        if (schema.members().isEmpty() || schema.members().getFirst().number() != 0) {
            int line = schema.members().isEmpty() ? schema.line() : schema.members().getFirst().line();
            scan.report(document.file(), line, "В начале " + schema.name()
                    + " нужно значение 0. Для существующего контракта сохраните номера остальных значений");
        }
    }
}
