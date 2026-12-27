package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlNode.ScalarType;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Общая семантика документов BSON. Отсутствующее значение означает, что выражение вычисляется при запуске. */
public final class MongoFields {
    private static final int MAX_FIELDS = 4096;

    private MongoFields() {
    }

    public static YamlNode at(List<YamlNode> args, int index) {
        return index >= 0 && index < args.size() ? args.get(index) : YamlNode.missing();
    }

    public static YamlNode pair(String key, YamlNode value) {
        if (key == null) {
            return YamlNode.missing();
        }
        return YamlNode.map(1, Map.of(key, value));
    }

    public static YamlNode number(long value) {
        return YamlNode.scalar(1, Long.toString(value), ScalarType.NUMBER);
    }

    public static Long integer(YamlNode node) {
        if (node.scalarType() != ScalarType.NUMBER || node.text().length() > 60) {
            return null;
        }
        try {
            return new BigDecimal(node.text()).longValueExact();
        } catch (NumberFormatException | ArithmeticException invalid) {
            return null;
        }
    }

    public static String string(YamlNode node) {
        return node.scalarType() == ScalarType.STRING ? node.text() : null;
    }

    public static boolean invalidPath(String path) {
        return path.isEmpty() || path.startsWith(".") || path.endsWith(".") || path.contains("..");
    }

    public static boolean dollarField(String path, String allowed) {
        if (!path.contains("$")) {
            return false;
        }
        for (String segment : path.split("\\.")) {
            if (segment.startsWith("$") && !segment.equals(allowed) && !segment.equals("$ref")
                    && !segment.equals("$id") && !segment.equals("$db")) {
                return true;
            }
        }
        return false;
    }

    public static boolean prefix(String parent, String child) {
        return child.length() > parent.length() && child.startsWith(parent) && child.charAt(parent.length()) == '.';
    }

    /** Проверяем по границам сегментов, чтобы не спутать name с nameKey. */
    public static boolean collision(Collection<String> paths) {
        Set<String> seen = new HashSet<>();
        for (String path : paths) {
            if (!seen.add(path)) {
                return true;
            }
        }
        for (String path : paths) {
            if (path.length() > MAX_FIELDS) {
                continue;
            }
            for (int i = path.indexOf('.'); i >= 0; i = path.indexOf('.', i + 1)) {
                if (seen.contains(path.substring(0, i))) {
                    return true;
                }
            }
        }
        return false;
    }

    public static YamlNode merge(YamlNode left, YamlNode right) {
        if (!left.isMap() || !right.isMap() || left.entries().size() + right.entries().size() > MAX_FIELDS) {
            return YamlNode.missing();
        }
        Map<String, YamlNode> map = new LinkedHashMap<>(left.entries());
        map.putAll(right.entries());
        return YamlNode.map(1, map);
    }

    public static boolean knownScalar(YamlNode node) {
        return node.isScalar() && node.scalarType() != ScalarType.UNKNOWN;
    }
}
