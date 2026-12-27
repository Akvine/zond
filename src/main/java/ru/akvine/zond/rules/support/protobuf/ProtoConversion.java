package ru.akvine.zond.rules.support.protobuf;

import ru.akvine.zond.rules.support.protobuf.ProtoDocument.Member;

/** Направление проверки — новый читатель получает данные старого писателя. */
public final class ProtoConversion {
    public enum Change {
        SAFE, INCOMPATIBLE, RANGE, UTF8, PRESENCE
    }

    public enum Encoding {
        VARINT, ZIGZAG, FIXED_32, FIXED_64, FLOAT, DOUBLE, TEXT, UNKNOWN
    }

    private ProtoConversion() {
    }

    public static Change compare(Member before, Member after, String syntax) {
        if (before.label().equals("repeated") && !after.label().equals("repeated")
                || !before.label().equals("required") && after.label().equals("required")) {
            return Change.INCOMPATIBLE;
        }
        Change change = field(before.type(), after.type());
        if (change == Change.SAFE && syntax.equals("proto3") && explicit(before) && after.label().isEmpty()
                && encoding(after.type()) != Encoding.UNKNOWN) {
            return Change.PRESENCE;
        }
        return change;
    }

    private static boolean explicit(Member member) {
        return member.label().startsWith("oneof:") || member.label().equals("optional")
                || member.label().equals("required");
    }

    private static Change field(String previous, String current) {
        if (previous.equals(current)) {
            return Change.SAFE;
        }
        if (map(previous) && map(current)) {
            int oldSplit = previous.indexOf(',');
            int newSplit = current.indexOf(',');
            Change key = scalar(previous.substring(4, oldSplit), current.substring(4, newSplit));
            Change value = scalar(previous.substring(oldSplit + 1, previous.length() - 1),
                    current.substring(newSplit + 1, current.length() - 1));
            if (key == Change.INCOMPATIBLE || value == Change.INCOMPATIBLE) {
                return Change.INCOMPATIBLE;
            }
            return key == Change.SAFE ? value : key;
        }
        return scalar(previous, current);
    }

    private static boolean map(String type) {
        return type.startsWith("map<") && type.endsWith(">") && type.indexOf(',') > 4;
    }

    private static Change scalar(String previous, String current) {
        if (previous.equals(current)) {
            return Change.SAFE;
        }
        Encoding source = encoding(previous);
        Encoding target = encoding(current);
        if (source == Encoding.UNKNOWN || target == Encoding.UNKNOWN) {
            return Change.SAFE;
        }
        if (source != target) {
            return Change.INCOMPATIBLE;
        }
        if (source == Encoding.TEXT) {
            return previous.equals("bytes") ? Change.UTF8 : Change.SAFE;
        }
        boolean widening = switch (previous) {
            case "bool" -> true;
            case "sint32" -> current.equals("sint64");
            case "int32" -> current.equals("int64");
            case "uint32" -> current.equals("uint64") || current.equals("int64");
            default -> false;
        };
        return widening ? Change.SAFE : Change.RANGE;
    }

    private static Encoding encoding(String value) {
        return switch (value) {
            case "int32", "int64", "uint32", "uint64", "bool" -> Encoding.VARINT;
            case "sint32", "sint64" -> Encoding.ZIGZAG;
            case "fixed32", "sfixed32" -> Encoding.FIXED_32;
            case "fixed64", "sfixed64" -> Encoding.FIXED_64;
            case "float" -> Encoding.FLOAT;
            case "double" -> Encoding.DOUBLE;
            case "string", "bytes" -> Encoding.TEXT;
            default -> Encoding.UNKNOWN;
        };
    }
}
