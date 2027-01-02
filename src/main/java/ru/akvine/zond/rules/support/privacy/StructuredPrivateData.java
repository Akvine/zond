package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.parsers.XmlParser;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlParser;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.json.JsonFactory;

import java.io.Reader;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

public final class StructuredPrivateData {
    private static final JsonFactory JSON = new JsonFactory();
    private static final Set<String> METADATA = Set.of("schema", "examples", "example", "developers", "author", "authors");
    private static final Set<String> SPEC_FIELDS = Set.of("type", "description", "format", "required", "properties");
    private static final List<String> NAMES = List.of("name", "key", "property");
    private static final Set<String> VALUES = Set.of("value", "defaultValue");
    private static final Set<String> VIEW_NAMESPACES = Set.of(
            "http://jmix.io/schema/flowui/view", "https://jmix.io/schema/flowui/view");
    private static final Pattern MESSAGE_REFERENCE = Pattern.compile("msg://[a-zA-Z0-9_][a-zA-Z0-9_./$-]*");
    private final SensitiveFindings findings;

    public StructuredPrivateData(SensitiveFindings findings) {
        this.findings = findings;
    }

    /** Массив читается по элементу. Строки с данными не удерживаются в памяти до конца сканирования. */
    public boolean json(Reader input, boolean settings) {
        try (JsonParser parser = JSON.createParser(input)) {
            ArrayDeque<Container> stack = new ArrayDeque<>();
            JsonToken token;
            while ((token = parser.nextToken()) != null) {
                if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
                    if (stack.size() >= 128) {
                        return false;
                    }
                    String name = parser.currentName();
                    boolean inherited = !stack.isEmpty() && stack.peek().sample;
                    stack.push(new Container(name == null ? "" : name, inherited, token == JsonToken.START_OBJECT));
                } else if (token == JsonToken.END_OBJECT || token == JsonToken.END_ARRAY) {
                    if (stack.isEmpty()) {
                        return false;
                    }
                    Container completed = stack.pop();
                    if (completed.value != null && !completed.key.isEmpty()) {
                        findings.value(completed.line, completed.key, completed.value,
                                settings && !SPEC_FIELDS.contains(completed.name), completed.sample);
                    }
                } else if (token == JsonToken.VALUE_STRING || token == JsonToken.VALUE_NUMBER_INT) {
                    String name = parser.currentName();
                    Container container = stack.peek();
                    String parent = container == null ? "" : container.name;
                    String key = name == null ? parent : name;
                    String value = parser.getString();
                    int line = parser.currentTokenLocation().getLineNr();
                    if (container != null && container.object && name != null) {
                        container.record(name, value, line);
                    }
                    if (key.equals("key") && !parent.isEmpty()) {
                        key = parent + ".key";
                    }
                    findings.value(line, key, value, settings && !SPEC_FIELDS.contains(parent),
                            container != null && container.sample);
                }
            }
            return true;
        } catch (RuntimeException invalid) {
            // Сообщение парсера может содержать значение из документа.
            return false;
        }
    }

    /** Порядок полей JSON произволен. Соседние объекты массива не должны обмениваться ключами. */
    public static final class Container {
        private final String name;
        private final boolean sample;
        private final boolean object;
        private String key = "";
        private int priority = Integer.MAX_VALUE;
        private String value;
        private int line;

        public Container(String name, boolean inherited, boolean object) {
            this.name = name;
            this.sample = inherited || METADATA.contains(name);
            this.object = object;
        }

        public void record(String field, String text, int number) {
            int rank = NAMES.indexOf(field);
            if (rank >= 0 && rank <= priority && !text.isBlank() && text.length() <= 256) {
                key = text;
                priority = rank;
            } else if (VALUES.contains(field) && text.length() <= 16_384) {
                value = text;
                line = number;
            }
        }
    }

    public boolean yaml(List<String> lines, boolean settings) {
        Optional<List<YamlNode>> documents = YamlParser.parse(lines);
        if (documents.isEmpty()) {
            return false;
        }
        for (YamlNode node : documents.get()) {
            inspect(node, "", settings, false);
        }
        return true;
    }

    public void inspect(YamlNode node, String parent, boolean settings, boolean sample) {
        if (node.isScalar()) {
            findings.value(node.line(), parent, node.text(), settings, sample);
            return;
        }
        for (Map.Entry<String, YamlNode> entry : node.entries().entrySet()) {
            String name = entry.getKey();
            String key = name.equals("key") && !parent.isEmpty() ? parent + ".key" : name;
            if (VALUES.contains(name)) {
                key = NAMES.stream().map(node::get).map(YamlNode::text)
                        .filter(label -> !label.isBlank()).findFirst().orElse(key);
            }
            inspect(entry.getValue(), key, settings && !SPEC_FIELDS.contains(parent),
                    sample || METADATA.contains(name));
        }
        for (YamlNode item : node.items()) {
            inspect(item, parent, settings, sample);
        }
    }

    public boolean xml(List<String> lines, boolean settings) {
        Optional<XmlElement> root = XmlParser.parse(lines);
        if (root.isEmpty()) {
            return false;
        }
        ArrayDeque<XmlElement> queue = new ArrayDeque<>();
        XmlElement document = root.orElseThrow();
        queue.add(document);
        boolean view = (document.name().equals("view") || document.name().equals("fragment"))
                && VIEW_NAMESPACES.contains(document.attribute("xmlns"));
        Set<XmlElement> labels = view ? Collections.newSetFromMap(new IdentityHashMap<>()) : Set.of();
        while (!queue.isEmpty()) {
            XmlElement element = queue.removeFirst();
            String name = element.name();
            if (view && name.equals("loginForm")) {
                for (XmlElement child : element.children()) {
                    if (child.name().equals("form") || child.name().equals("errorMessage")) {
                        labels.add(child);
                    }
                }
            }
            String property = element.attributes().getOrDefault("name", element.attributes().getOrDefault("key", name));
            if (!element.children().isEmpty()) {
                String label = element.attribute("name");
                if (label.isBlank()) {
                    label = NAMES.stream().map(element::childText).filter(text -> !text.isBlank()).findFirst().orElse("");
                }
                if (!label.isBlank()) {
                    for (XmlElement child : element.children()) {
                        if (VALUES.contains(child.name()) && child.children().isEmpty()) {
                            findings.value(child.line(), label, child.text(), settings, false);
                        }
                    }
                }
            }
            boolean contact = name.equalsIgnoreCase("email") || name.equalsIgnoreCase("developer");
            if (element.children().isEmpty()) {
                findings.value(element.line(), property, element.text(), settings, contact);
            }
            for (Map.Entry<String, String> attribute : element.attributes().entrySet()) {
                String key = attribute.getKey().equals("value") ? property : attribute.getKey();
                // Ссылка на подпись поля пароля в форме входа. Содержимое всё равно проверяется.
                boolean caption = view && attribute.getKey().equals("password") && labels.contains(element)
                        && MESSAGE_REFERENCE.matcher(attribute.getValue()).matches();
                findings.value(element.line(), key, attribute.getValue(), settings && !caption, contact);
            }
            queue.addAll(element.children());
        }
        return true;
    }
}
