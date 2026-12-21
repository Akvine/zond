package ru.akvine.zond.loaders;

import com.github.javaparser.ast.DataKey;
import ru.akvine.zond.rules.files.ConfigKeys;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.json.JsonFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Точные имена из метаданных выбранных зависимостей модуля. Группы и примеры значений ключами не являются. */
public final class SpringPropertyMetadata {
    public static final DataKey<SpringPropertyMetadata> KEY = new DataKey<>() {};
    private static final Pattern INDEX = Pattern.compile("\\[\\d+\\]$");
    private static final JsonFactory JSON = new JsonFactory();
    private final List<Archive> archives;

    public SpringPropertyMetadata(List<Archive> archives) {
        this.archives = List.copyOf(archives);
    }

    public boolean recognizes(String normalizedKey) {
        String name = INDEX.matcher(normalizedKey).replaceFirst("");
        for (Archive archive : archives) {
            if (archive.names().contains(name)) {
                return true;
            }
        }
        return false;
    }

    /** Один ленивый набор на архив, общий только в пределах текущего сканирования. */
    public static final class Archive {
        private final Path file;
        private final ClassFiles.Pool pool;
        private volatile Set<String> names;

        public Archive(Path file, ClassFiles.Pool pool) {
            this.file = file;
            this.pool = pool;
        }

        public Path file() {
            return file;
        }

        public Set<String> names() {
            Set<String> known = names;
            return known != null ? known : load();
        }

        private synchronized Set<String> load() {
            if (names != null) {
                return names;
            }
            Set<String> keys = new HashSet<>();
            try (ClassFiles input = pool.open(file)) {
                keys.addAll(parse(input.springMetadata(false)));
                keys.addAll(parse(input.springMetadata(true)));
            } catch (IOException ignored) {
                // Отсутствие доступного описания свойства не доказывает его использование.
            }
            names = Set.copyOf(keys);
            return names;
        }
    }

    private static Set<String> parse(byte[] bytes) {
        if (bytes == null) {
            return Set.of();
        }
        Set<String> result = new HashSet<>();
        try (JsonParser parser = JSON.createParser(bytes)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return Set.of();
            }
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String field = parser.currentName();
                if (parser.nextToken() == JsonToken.START_ARRAY && field.equals("properties")) {
                    readProperties(parser, result);
                } else {
                    parser.skipChildren();
                }
            }
            if (parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null) {
                return Set.of();
            }
        } catch (JacksonException invalidMetadata) {
            return Set.of();
        }
        return result;
    }

    private static void readProperties(JsonParser parser, Set<String> result) {
        JsonToken token;
        while ((token = parser.nextToken()) != null && token != JsonToken.END_ARRAY) {
            if (token != JsonToken.START_OBJECT) {
                parser.skipChildren();
                continue;
            }
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String field = parser.currentName();
                if (parser.nextToken() == JsonToken.VALUE_STRING && field.equals("name")) {
                    String name = parser.getString();
                    if (!name.isBlank() && name.length() <= 512) {
                        result.add(ConfigKeys.normalize(name));
                    }
                } else {
                    parser.skipChildren();
                }
            }
        }
    }
}
