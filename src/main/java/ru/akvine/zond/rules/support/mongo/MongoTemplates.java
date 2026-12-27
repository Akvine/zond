package ru.akvine.zond.rules.support.mongo;

import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.parsers.JsonDocument;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.QueryTexts;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** Параметр запроса может оказаться числом, массивом или целым поддокументом.
 * Сохраняем остальные литералы и оставляем место параметра неизвестным. */
public final class MongoTemplates {
    private static final String PLACEHOLDER = "__zond_unknown_mongo_value__";
    private static final Pattern PARAMETER = Pattern.compile("\\?[0-9]+");

    private MongoTemplates() {
    }

    public static YamlNode document(Expression expression) {
        return QueryTexts.constant(expression).map(MongoTemplates::read).orElse(YamlNode.missing());
    }

    public static YamlNode read(String input) {
        if (input.length() > 262_144 || input.contains("#{") || input.contains("${") || input.contains(PLACEHOLDER)) {
            return YamlNode.missing();
        }
        if (input.indexOf('?') < 0) {
            return JsonDocument.mongo(input).orElse(YamlNode.missing());
        }
        StringBuilder text = new StringBuilder(input.length());
        char quote = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (quote != 0) {
                text.append(c);
                if (c == '\\' && i + 1 < input.length()) {
                    text.append(input.charAt(++i));
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
                text.append(c);
            } else if (c == '?' && i + 1 < input.length() && Character.isDigit(input.charAt(i + 1))) {
                while (i + 1 < input.length() && Character.isDigit(input.charAt(i + 1))) {
                    i++;
                }
                text.append('"').append(PLACEHOLDER).append('"');
            } else {
                text.append(c);
            }
            if (text.length() > 262_144) {
                return YamlNode.missing();
            }
        }
        return JsonDocument.mongo(text.toString()).map(MongoTemplates::replace).orElse(YamlNode.missing());
    }

    private static YamlNode replace(YamlNode node) {
        if (node.isMap()) {
            Map<String, YamlNode> values = new LinkedHashMap<>();
            for (Map.Entry<String, YamlNode> entry : node.entries().entrySet()) {
                if (parameterized(entry.getKey())) {
                    return YamlNode.missing();
                }
                values.put(entry.getKey(), replace(entry.getValue()));
            }
            return YamlNode.map(node.line(), values);
        }
        if (node.isList()) {
            return YamlNode.list(node.line(), node.items().stream().map(MongoTemplates::replace).toList());
        }
        return parameterized(node.text()) ? YamlNode.missing() : node;
    }

    private static boolean parameterized(String text) {
        return text.equals(PLACEHOLDER) || PARAMETER.matcher(text).find();
    }
}
