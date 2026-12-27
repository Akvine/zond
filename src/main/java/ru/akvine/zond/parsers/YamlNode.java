package ru.akvine.zond.parsers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Узел разобранного YAML: значение, словарь либо список - вместе со строкой файла.
 * Отсутствующий узел - тоже узел, только пустой: цепочку get("spec").get("template") можно писать без проверок.
 */
public final class YamlNode {
    public enum ScalarType {
        STRING, NUMBER, BOOLEAN, NULL, UNKNOWN
    }

    public enum Shape {
        MISSING, SCALAR, MAP, LIST
    }

    private static final YamlNode MISSING = new YamlNode(0, null, Map.of(), List.of(),
            ScalarType.UNKNOWN, Shape.MISSING);

    private final Shape shape;
    private final int line;
    private final String text;
    private final ScalarType scalarType;
    private final Map<String, YamlNode> entries;
    private final List<YamlNode> items;

    private YamlNode(int line, String text, Map<String, YamlNode> entries, List<YamlNode> items,
                     ScalarType scalarType, Shape shape) {
        this.shape = shape;
        this.scalarType = scalarType;
        this.line = line;
        this.text = text;
        this.entries = entries;
        this.items = items;
    }

    public static YamlNode scalar(int line, String text) {
        return scalar(line, text, ScalarType.STRING);
    }

    public static YamlNode scalar(int line, String text, ScalarType type) {
        return new YamlNode(line, text, Map.of(), List.of(), type, Shape.SCALAR);
    }

    public ScalarType scalarType() {
        return scalarType;
    }

    public static YamlNode map(int line, Map<String, YamlNode> entries) {
        return new YamlNode(line, null, new LinkedHashMap<>(entries), List.of(), ScalarType.UNKNOWN, Shape.MAP);
    }

    public static YamlNode list(int line, List<YamlNode> items) {
        return new YamlNode(line, null, Map.of(), List.copyOf(items), ScalarType.UNKNOWN, Shape.LIST);
    }

    public static YamlNode missing() {
        return MISSING;
    }

    /**
     * @return строка файла: у значения словаря - строка его ключа, у элемента списка - строка, где он начинается
     */
    public int line() {
        return line;
    }

    public boolean exists() {
        return this != MISSING;
    }

    public boolean isScalar() {
        return shape == Shape.SCALAR;
    }

    public boolean isMap() {
        return shape == Shape.MAP;
    }

    public boolean isList() {
        return shape == Shape.LIST;
    }

    /**
     * @return значение без кавычек либо пустая строка, если узел - не значение
     */
    public String text() {
        return text == null ? "" : text;
    }

    /**
     * @return true, если значение равно ожидаемому без учета регистра: true, "True", yes пишут по-разному
     */
    public boolean is(String expected) {
        return text != null && text.trim().equalsIgnoreCase(expected);
    }

    /**
     * @return узел по ключу словаря либо отсутствующий узел
     */
    public YamlNode get(String key) {
        return entries.getOrDefault(key, MISSING);
    }

    public Map<String, YamlNode> entries() {
        return entries;
    }

    public List<YamlNode> items() {
        return items;
    }

    /**
     * Обходит все пары "ключ - значение" на любой глубине, включая вложенные в списки
     */
    public void visit(BiConsumer<String, YamlNode> visitor) {
        entries.forEach((key, node) -> {
            visitor.accept(key, node);
            node.visit(visitor);
        });
        items.forEach(item -> item.visit(visitor));
    }
}
