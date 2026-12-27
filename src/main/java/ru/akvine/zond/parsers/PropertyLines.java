package ru.akvine.zond.parsers;

import ru.akvine.zond.models.ConfigProperty;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Общий разбор .properties с сохранением повторов, номеров строк и границ документов Spring. */
public final class PropertyLines {
    private static final Pattern SIMPLE = Pattern.compile("^([^=:\\s]+)\\s*[=:]?\\s*(.*)$");

    private PropertyLines() {
    }

    public static List<ConfigProperty> parse(List<String> lines, List<Integer> documentEnds) {
        List<ConfigProperty> properties = new ArrayList<>();
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            if (index == 0 && line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
            if (line.equals("#---") || line.equals("!---")) {
                documentEnds.add(properties.size());
            }
            line = line.stripLeading();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) {
                continue;
            }
            int first = index + 1;
            if (continued(line)) {
                StringBuilder logical = new StringBuilder();
                while (continued(line) && index + 1 < lines.size()) {
                    logical.append(line, 0, line.length() - 1);
                    line = lines.get(++index).stripLeading();
                }
                line = logical.append(line).toString();
            }
            ConfigProperty property = entry(line, first);
            if (property != null) {
                properties.add(property);
            }
        }
        documentEnds.add(properties.size());
        return properties;
    }

    private static ConfigProperty entry(String line, int number) {
        // Для обычных строк не создаём Properties на каждое свойство. Экранирование поручаем JDK.
        if (line.indexOf('\\') >= 0) {
            Properties decoded = new Properties();
            try {
                decoded.load(new StringReader(line));
                Set<String> names = decoded.stringPropertyNames();
                if (!names.isEmpty()) {
                    String key = names.iterator().next();
                    return new ConfigProperty(key, decoded.getProperty(key).trim(), number);
                }
            } catch (IllegalArgumentException | IOException ignored) {
                // Ошибка escape-последовательности в одной строке не мешает разобрать следующие строки.
            }
        }
        Matcher match = SIMPLE.matcher(line);
        return match.matches() ? new ConfigProperty(match.group(1), match.group(2).trim(), number) : null;
    }

    private static boolean continued(String line) {
        int slashes = 0;
        for (int index = line.length() - 1; index >= 0 && line.charAt(index) == '\\'; index--) {
            slashes++;
        }
        return slashes % 2 == 1;
    }
}
