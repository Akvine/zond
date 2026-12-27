package ru.akvine.zond.parsers;

import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;
import ru.akvine.zond.models.DuplicateKey;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Разбор YAML библиотекой SnakeYAML. Берется только дерево узлов: объекты по тегам не создаются,
 * поэтому незнакомые теги (!reference в GitLab CI) и чужие файлы разбору не мешают.
 */
public final class YamlParser {
    private static final int MAX_DEPTH = 50;
    private static final int MAX_EXPANDED_NODES = 200_000;
    private static final int MAX_KEY_CHARS = 8_000_000;

    private YamlParser() {
    }

    public static Optional<List<YamlNode>> parse(List<String> lines) {
        return parse(lines, new ArrayList<>());
    }

    public static Optional<List<YamlNode>> parse(List<String> lines, List<DuplicateKey> duplicates) {
        Conversion conversion = new Conversion();
        try {
            List<YamlNode> documents = new ArrayList<>();
            for (Node document : new Yaml().composeAll(new StringReader(String.join("\n", lines)))) {
                if (document != null) {
                    documents.add(conversion.convert(document, lineOf(document), 0, ""));
                }
            }
            duplicates.addAll(conversion.duplicates);
            return Optional.of(documents);
        } catch (RuntimeException exception) {
            // Незавершённый шаблон сборки или слишком большое раскрытие ссылок. Частичный результат не выдаём.
            return Optional.empty();
        }
    }

    private static int lineOf(Node node) {
        return node.getStartMark().getLine() + 1;
    }

    /** Состояние ограничено одним файлом. Якорь можно использовать повторно после выхода из его ветви. */
    public static final class Conversion {
        private final Set<Node> active = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<DuplicateKey> duplicates = new ArrayList<>();
        private final Set<Integer> reportedOffsets = new HashSet<>();
        private int nodesLeft = MAX_EXPANDED_NODES;
        private int charactersLeft = MAX_KEY_CHARS;

        private YamlNode convert(Node node, int line, int depth, String path) {
            if (depth > MAX_DEPTH || active.contains(node)) {
                return YamlNode.missing();
            }
            if (--nodesLeft < 0 || (charactersLeft -= path.length()) < 0) {
                throw new IllegalArgumentException("Слишком большое дерево YAML после раскрытия ссылок");
            }
            if (node instanceof ScalarNode scalar) {
                return YamlNode.scalar(line, scalar.getValue(), scalarType(scalar));
            }
            active.add(node);
            try {
                if (node instanceof MappingNode mapping) {
                    return mapping(mapping, line, depth, path);
                }
                if (node instanceof SequenceNode sequence) {
                    List<YamlNode> items = new ArrayList<>();
                    for (Node item : sequence.getValue()) {
                        String itemPath = path + "[" + items.size() + "]";
                        items.add(convert(item, lineOf(item), depth + 1, itemPath));
                    }
                    return YamlNode.list(line, items);
                }
                return YamlNode.missing();
            } finally {
                active.remove(node);
            }
        }

        private YamlNode.ScalarType scalarType(ScalarNode scalar) {
            Tag tag = scalar.getTag();
            if (Tag.INT.equals(tag) || Tag.FLOAT.equals(tag)) {
                return YamlNode.ScalarType.NUMBER;
            }
            if (Tag.BOOL.equals(tag)) {
                // YAML 1.1 также считает yes/no и on/off логическими. В OpenAPI они могут быть строками.
                String text = scalar.getValue();
                if (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false")) {
                    return YamlNode.ScalarType.BOOLEAN;
                }
                return YamlNode.ScalarType.UNKNOWN;
            }
            if (Tag.NULL.equals(tag)) {
                return YamlNode.ScalarType.NULL;
            }
            return Tag.STR.equals(tag) ? YamlNode.ScalarType.STRING : YamlNode.ScalarType.UNKNOWN;
        }

        private YamlNode mapping(MappingNode mapping, int line, int depth, String path) {
            Map<String, YamlNode> entries = new LinkedHashMap<>();
            Map<String, YamlNode> inherited = null;
            for (NodeTuple tuple : mapping.getValue()) {
                if (!(tuple.getKeyNode() instanceof ScalarNode key)) {
                    continue;
                }
                if (Tag.MERGE.equals(key.getTag())) {
                    if (inherited == null) {
                        inherited = new LinkedHashMap<>();
                    }
                    merge(inherited, convert(tuple.getValueNode(), lineOf(key), depth + 1, path));
                    continue;
                }
                String name = key.getValue();
                String child = path.isEmpty() ? name : path + "." + name;
                YamlNode value = convert(tuple.getValueNode(), lineOf(key), depth + 1, child);
                YamlNode previous = entries.put(name, value);
                if (previous != null && reportedOffsets.add(key.getStartMark().getIndex())) {
                    duplicates.add(new DuplicateKey(child, previous.line(), lineOf(key)));
                }
            }
            if (inherited != null) {
                inherited.forEach(entries::putIfAbsent);
            }
            return YamlNode.map(line, entries);
        }

        private void merge(Map<String, YamlNode> target, YamlNode source) {
            // Явные поля имеют приоритет. В последовательности ссылок более ранняя задаёт значение первой.
            source.entries().forEach(target::putIfAbsent);
            for (YamlNode item : source.items()) {
                item.entries().forEach(target::putIfAbsent);
            }
        }
    }
}
