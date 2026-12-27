package ru.akvine.zond.parsers;

import ru.akvine.zond.models.DuplicateKey;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonReadFeature;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** JSON и YAML приводим к одному дереву с сохранением строк ключей и повторных объявлений. */
public final class JsonDocument {
    private static final JsonFactory JSON = new JsonFactory();
    private static final JsonFactory BSON = JsonFactory.builder()
            .enable(JsonReadFeature.ALLOW_SINGLE_QUOTES, JsonReadFeature.ALLOW_UNQUOTED_PROPERTY_NAMES,
                    JsonReadFeature.ALLOW_TRAILING_COMMA, JsonReadFeature.ALLOW_JAVA_COMMENTS)
            .build();
    private static final int MAX_DEPTH = 50;
    private static final int MAX_NODES = 200_000;
    private int remaining = MAX_NODES;
    private final List<DuplicateKey> duplicates = new ArrayList<>();

    private JsonDocument() {
    }

    public static Optional<YamlNode> parse(List<String> lines, List<DuplicateKey> duplicates) {
        try (JsonParser reader = JSON.createParser(String.join("\n", lines))) {
            if (reader.nextToken() != JsonToken.START_OBJECT) {
                return Optional.empty();
            }
            JsonDocument document = new JsonDocument();
            YamlNode root = document.read(reader, line(reader), 0);
            if (reader.nextToken() != null) {
                return Optional.empty();
            }
            duplicates.addAll(document.duplicates);
            return Optional.of(root);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    /** Подмножество литералов MongoDB. Никакие функции JavaScript здесь не вызываются. */
    public static Optional<YamlNode> mongo(String text) {
        if (text.isBlank() || text.length() > 262_144) {
            return Optional.empty();
        }
        try (JsonParser reader = BSON.createParser(text)) {
            JsonToken first = reader.nextToken();
            if (first != JsonToken.START_OBJECT && first != JsonToken.START_ARRAY) {
                return Optional.empty();
            }
            JsonDocument document = new JsonDocument();
            YamlNode root = document.read(reader, line(reader), 0);
            if (reader.nextToken() != null || !document.duplicates.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(root);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    private YamlNode read(JsonParser reader, int line, int depth) {
        if (depth > MAX_DEPTH || --remaining < 0) {
            throw new IllegalArgumentException("Превышено ограничение дерева JSON");
        }
        if (reader.currentToken() == JsonToken.START_OBJECT) {
            Map<String, YamlNode> values = new LinkedHashMap<>();
            while (reader.nextToken() == JsonToken.PROPERTY_NAME) {
                String name = reader.currentName();
                int keyLine = line(reader);
                reader.nextToken();
                YamlNode prior = values.put(name, read(reader, keyLine, depth + 1));
                if (prior != null) {
                    duplicates.add(new DuplicateKey(name, prior.line(), keyLine));
                }
            }
            return YamlNode.map(line, values);
        }
        if (reader.currentToken() == JsonToken.START_ARRAY) {
            List<YamlNode> items = new ArrayList<>();
            while (reader.nextToken() != JsonToken.END_ARRAY) {
                items.add(read(reader, line(reader), depth + 1));
            }
            return YamlNode.list(line, items);
        }
        YamlNode.ScalarType type = switch (reader.currentToken()) {
            case VALUE_NULL -> YamlNode.ScalarType.NULL;
            case VALUE_FALSE, VALUE_TRUE -> YamlNode.ScalarType.BOOLEAN;
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> YamlNode.ScalarType.NUMBER;
            case VALUE_STRING -> YamlNode.ScalarType.STRING;
            default -> YamlNode.ScalarType.UNKNOWN;
        };
        String text = type == YamlNode.ScalarType.NULL ? "null" : reader.getString();
        return YamlNode.scalar(line, text, type);
    }

    private static int line(JsonParser reader) {
        return reader.currentTokenLocation().getLineNr();
    }
}
