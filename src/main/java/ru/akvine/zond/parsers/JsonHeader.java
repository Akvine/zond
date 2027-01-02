package ru.akvine.zond.parsers;

import ru.akvine.zond.enums.TextFileType;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.json.JsonFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/** Отбирает поддерживаемые документы по корневым полям. Вложенные объекты и массивы пропускаются целиком. */
public final class JsonHeader {
    private static final JsonFactory JSON = new JsonFactory();
    private static final Pattern API = Pattern.compile("(?:[a-z0-9.-]+/)?v\\d+(?:(?:alpha|beta)\\d+)?");
    private static final Pattern KIND = Pattern.compile("[A-Za-z][A-Za-z0-9]*");

    private JsonHeader() {
    }

    public static boolean matches(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json");
    }

    public static Optional<TextFileType> of(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path);
             JsonParser parser = JSON.createParser(input)) {
            return type(parser);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    public static Optional<TextFileType> of(List<String> lines) {
        try (JsonParser parser = JSON.createParser(String.join("\n", lines))) {
            return type(parser);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    private static Optional<TextFileType> type(JsonParser parser) {
        if (parser.nextToken() != JsonToken.START_OBJECT) {
            return Optional.empty();
        }
        boolean api = false;
        boolean kind = false;
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            String name = parser.currentName();
            if (parser.nextToken() != JsonToken.VALUE_STRING) {
                parser.skipChildren();
                continue;
            }
            if (name.equals("openapi") && OpenApiFormat.supported(parser.getString())) {
                return Optional.of(TextFileType.OPENAPI);
            }
            if (name.equals("zondQueryPlans") && parser.getString().equals("postgresql/1")) {
                return Optional.of(TextFileType.QUERY_PLAN);
            }
            if (name.equals("apiVersion")) {
                api = API.matcher(parser.getString()).matches();
            }
            if (name.equals("kind")) {
                kind = KIND.matcher(parser.getString()).matches();
            }
            if (api && kind) {
                return Optional.of(TextFileType.KUBERNETES);
            }
        }
        return Optional.empty();
    }
}
