package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.Violation.Step;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Origin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.UNKNOWN;

/**
 * Ленивая привязка прочитанных настроек внутри одного модуля. В кеш попадают только выводы и координаты.
 * Переменные окружения анализируются по их назначению, окружение процесса не читается.
 */
public final class PrivateSettings {
    public record Declaration(Path file, ConfigProperty property, boolean development, boolean conditional) {
        public PrivateValue locate(PrivateValue value, boolean alternatives) {
            if (!value.disclosed()) {
                return value;
            }
            String step = development ? "Значение задано в тестовом профиле" : "Источник указан в настройках";
            PrivateValue result = value.step(new Step(file, property.line(), step, 0));
            return development ? result.tentative() : result.indirect(conditional || alternatives);
        }
    }

    private static final int MAX_DEPTH = 12;
    private static final int MAX_VISITS = 96;
    private static final int MAX_TEXT = 65_536;
    private final Map<String, List<Declaration>> definitions = new HashMap<>();
    private final Map<String, PrivateValue> resolved = new HashMap<>();

    public PrivateSettings(List<ConfigFile> files) {
        for (ConfigFile file : files) {
            boolean profile = !ConfigKeys.profile(file.path()).isEmpty();
            boolean development = file.isNonProduction();
            boolean documents = file.documentEnds().size() > 1;
            for (ConfigProperty property : file.properties()) {
                if (property.key().isBlank() || property.key().length() > 512) {
                    continue;
                }
                String name = ConfigKeys.normalize(property.key());
                Declaration entry = new Declaration(file.path(), property,
                        development || file.profileLines().contains(property.line()), profile || documents);
                definitions.computeIfAbsent(name, unused -> new ArrayList<>()).add(entry);
            }
        }
    }

    public boolean empty() {
        return definitions.isEmpty();
    }

    public PrivateValue setting(String key) {
        if (key.isBlank() || key.length() > 512 || definitions.isEmpty()) {
            return UNKNOWN;
        }
        String name = ConfigKeys.normalize(key);
        if (!definitions.containsKey(name)) {
            return UNKNOWN;
        }
        return resolved.computeIfAbsent(name, ignored -> new Lookup().property(name, 0));
    }

    public PrivateValue template(String value) {
        return new Lookup().expand(value, 0);
    }

    public final class Lookup {
        private int remaining = MAX_VISITS;
        private final Set<String> path = new HashSet<>();

        public PrivateValue property(String normalized, int depth) {
            List<Declaration> entries = definitions.get(normalized);
            if (entries == null || depth > MAX_DEPTH || remaining <= 0 || !path.add(normalized)) {
                return UNKNOWN;
            }
            PrivateValue result = UNKNOWN;
            for (Declaration entry : entries) {
                if (--remaining < 0) {
                    break;
                }
                String text = entry.property().value();
                PrivateValue value = expand(text, depth + 1);
                result = result.or(entry.locate(value, entries.size() > 1));
            }
            path.remove(normalized);
            return result;
        }

        public PrivateValue expand(String text, int depth) {
            if (text == null || text.isBlank() || depth > MAX_DEPTH || remaining <= 0 || text.length() > MAX_TEXT) {
                return UNKNOWN;
            }
            if (!text.contains("${")) {
                return DiagnosticSources.literal(text);
            }
            PrivateValue result = UNKNOWN;
            int index = 0;
            while (remaining > 0) {
                int open = text.indexOf("${", index);
                if (open < 0) {
                    break;
                }
                int close = close(text, open + 2);
                if (close < 0) {
                    break;
                }
                index = close + 1;
                if (open > 0 && text.charAt(open - 1) == '\\') {
                    continue;
                }
                remaining--;
                String placeholder = text.substring(open, index);
                int separator = CredentialValues.separator(placeholder);
                int end = separator < 0 ? placeholder.length() - 1 : separator;
                String key = placeholder.substring(2, end).strip();
                if (key.isEmpty() || key.length() > 512) {
                    continue;
                }
                String name = ConfigKeys.normalize(key);
                PrivateValue source = DiagnosticLabels.key(key, Origin.CONFIGURATION);
                PrivateValue reference = property(name, depth + 1);
                result = result.or(reference.disclosed() ? reference : source);
                if (separator >= 0 && !guaranteed(name)) {
                    String fallback = placeholder.substring(separator + 1, placeholder.length() - 1);
                    result = result.or(expand(fallback, depth + 1).indirect(true));
                }
            }
            return result;
        }

        public boolean guaranteed(String key) {
            List<Declaration> entries = definitions.get(key);
            return entries != null && entries.stream().anyMatch(value -> !value.development() && !value.conditional());
        }
    }

    public static int close(String text, int from) {
        int nesting = 1;
        for (int i = from; i < text.length(); i++) {
            char next = text.charAt(i);
            if (next == '\\') {
                i++;
            } else if (next == '{') {
                nesting++;
            } else if (next == '}' && --nesting == 0) {
                return i;
            }
        }
        return -1;
    }
}
