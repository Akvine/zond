package ru.akvine.zond.loaders;

import org.springframework.stereotype.Component;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.DuplicateKey;
import ru.akvine.zond.parsers.PropertyLines;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class FileSystemConfigLoader implements ConfigLoader {
    private static final Pattern CONFIG_NAME = Pattern.compile("^(application|bootstrap).*\\.(properties|yml|yaml)$");
    private static final Pattern MICROPROFILE = Pattern.compile("^microprofile-config(?:-[\\w.-]+)?\\.properties$");
    private static final String PROPERTIES_EXTENSION = ".properties";
    // Имя из @PropertySource дано вместе с расширением, имя из spring.config.name - без него
    private static final Pattern CUSTOM_EXTENSION = Pattern.compile(".*\\.(properties|yml|yaml)$");

    // Каталоги сборки: там лежат копии тех же файлов
    private static final Set<String> BUILD_DIRECTORIES = Set.of("build", "target", "out", "node_modules");

    // Отступ, ключ и значение одной строки YAML
    private static final Pattern YAML_LINE = Pattern.compile("^(\\s*)([^\\s:#\\-][^:]*):(?:\\s+(.*))?$");
    private static final String YAML_DOCUMENT_SEPARATOR = "---";
    // on-profile бывает и списком: spring.config.activate.on-profile[0]
    private static final Pattern PROFILE_CONDITION =
            Pattern.compile("^spring\\.(config\\.activate\\.on-profile|profiles)(\\[\\d+])?$");
    private static final Set<String> YAML_BLOCK_MARKERS = Set.of("|", ">", "|-", ">-");

    /**
     * Ключ YAML на пути к текущей строке вместе с его отступом
     */
    public record YamlKey(int indent, String name) {
    }

    @Override
    public List<ConfigFile> load(Path root, Predicate<Path> included, Set<String> customNames) {
        Predicate<String> custom = customName(customNames);
        List<Path> paths = ResourceFiles.list(root, BUILD_DIRECTORIES,
                file -> isConfig(file, custom) && included.test(file));
        List<ConfigFile> files = new ArrayList<>();
        for (Path path : paths) {
            try {
                files.add(read(path));
            } catch (IOException failure) {
                // Ошибка кодировки в одном файле не должна скрывать настройки остальных модулей.
                System.err.println("Не удалось прочитать " + path + ": " + failure.getMessage());
            }
        }
        return files;
    }

    public ConfigFile read(Path path) throws IOException {
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        Set<Integer> profileLines = new HashSet<>();
        List<Integer> documentEnds = new ArrayList<>();
        List<DuplicateKey> duplicates = new ArrayList<>();
        List<ConfigProperty> properties = path.getFileName().toString().endsWith(PROPERTIES_EXTENSION)
                ? parseProperties(lines, profileLines, documentEnds)
                : parseYaml(lines, profileLines, documentEnds, duplicates);
        boolean yaml = !path.getFileName().toString().endsWith(PROPERTIES_EXTENSION);
        return new ConfigFile(path, properties, Set.copyOf(profileLines), List.copyOf(documentEnds),
                List.copyOf(duplicates), comments(lines, yaml));
    }

    public static List<ConfigFile.Comment> comments(List<String> lines, boolean yaml) {
        List<ConfigFile.Comment> result = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String text = lines.get(i);
            int offset = commentOffset(text, yaml);
            if (offset >= 0 && text.length() - offset >= 5 && text.length() - offset <= 262_144) {
                result.add(new ConfigFile.Comment(i + 1, text.substring(offset)));
            }
        }
        return List.copyOf(result);
    }

    public static int commentOffset(String text, boolean yaml) {
        if (text.indexOf('#') == -1 && (yaml || text.indexOf('!') == -1)) {
            return -1;
        }
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (!yaml) {
                if (!Character.isWhitespace(current)) {
                    return current == '#' || current == '!' ? i : -1;
                }
            } else if (quote == 0) {
                if (current == '#' && (i == 0 || Character.isWhitespace(text.charAt(i - 1)))) {
                    return i;
                }
                if (current == '"' || current == '\'') {
                    quote = current;
                }
            } else if (quote == '"' && current == '\\') {
                i++;
            } else if (current == quote) {
                quote = 0;
            }
        }
        return -1;
    }

    public boolean isConfig(Path path, Predicate<String> custom) {
        String name = path.getFileName().toString();
        if (!name.endsWith(PROPERTIES_EXTENSION) && !name.endsWith(".yml") && !name.endsWith(".yaml")) {
            return false;
        }
        Path parent = path.getParent();
        return CONFIG_NAME.matcher(name).matches() || custom.test(name)
                || parent != null && parent.endsWith("META-INF") && MICROPROFILE.matcher(name).matches();
    }

    // thingsboard -> thingsboard.yml, thingsboard-dev.properties; recaptcha.properties - только сам этот файл
    private Predicate<String> customName(Set<String> customNames) {
        List<Pattern> patterns = customNames.stream()
                .map(name -> CUSTOM_EXTENSION.matcher(name).matches()
                        ? Pattern.compile(Pattern.quote(name))
                        : Pattern.compile(Pattern.quote(name) + "(-[^.]+)?\\.(properties|yml|yaml)"))
                .toList();
        return name -> patterns.stream().anyMatch(pattern -> pattern.matcher(name).matches());
    }

    public List<ConfigProperty> parseProperties(List<String> lines, Set<Integer> profileLines, List<Integer> documentEnds) {
        List<ConfigProperty> properties = PropertyLines.parse(lines, documentEnds);
        int start = 0;
        for (int end : documentEnds) {
            markProfileDocument(properties.subList(start, end), profileLines);
            start = end;
        }
        return properties;
    }

    /**
     * Документ с условием spring.config.activate.on-profile (до Spring Boot 2.4 - spring.profiles) действует
     * только в названных профилях. Если это профили разработки и тестов, его свойства в рабочую среду не попадают
     */
    private void markProfileDocument(List<ConfigProperty> document, Set<Integer> profileLines) {
        boolean nonProduction = document.stream()
                .filter(property -> PROFILE_CONDITION.matcher(property.key()).matches())
                .anyMatch(property -> ConfigFile.isNonProductionProfile(property.value()));
        if (nonProduction) {
            document.forEach(property -> profileLines.add(property.line()));
        }
    }

    // Ключи вложенных словарей соединяются точкой, элементы списков получают индекс - так же свойства
    // называет Spring: app.servers[0].host
    public List<ConfigProperty> parseYaml(List<String> lines, Set<Integer> profileLines, List<Integer> documentEnds) {
        return parseYaml(lines, profileLines, documentEnds, new ArrayList<>());
    }

    private List<ConfigProperty> parseYaml(List<String> lines, Set<Integer> profileLines,
                                           List<Integer> documentEnds, List<DuplicateKey> duplicates) {
        Optional<List<YamlNode>> documents = YamlParser.parse(lines, duplicates);
        if (documents.isEmpty()) {
            // Файл с подстановками сборки (@project.version@) - не корректный YAML, но ключи в нем прочитать можно
            return parseYamlByLines(lines, profileLines, documentEnds);
        }
        List<ConfigProperty> properties = new ArrayList<>();
        for (YamlNode document : documents.get()) {
            int documentStart = properties.size();
            flatten("", document, properties);
            documentEnds.add(properties.size());
            markProfileDocument(properties.subList(documentStart, properties.size()), profileLines);
        }
        return properties;
    }

    private void flatten(String prefix, YamlNode node, List<ConfigProperty> properties) {
        if (node.isScalar()) {
            // Пустая строка всё равно задаёт ключ и может переопределять значение предыдущего документа.
            if (!prefix.isEmpty()) {
                properties.add(new ConfigProperty(prefix, node.text(), node.line()));
            }
            return;
        }
        node.entries().forEach((key, value) -> flatten(prefix.isEmpty() ? key : prefix + "." + key, value, properties));
        for (int index = 0; index < node.items().size(); index++) {
            flatten(prefix + "[" + index + "]", node.items().get(index), properties);
        }
    }

    // Запасной разбор по строкам: вложенные ключи со скалярными значениями, без списков и многострочных блоков
    public List<ConfigProperty> parseYamlByLines(List<String> lines, Set<Integer> profileLines, List<Integer> documentEnds) {
        List<ConfigProperty> properties = new ArrayList<>();
        Deque<YamlKey> path = new ArrayDeque<>();
        int documentStart = 0;

        for (int index = 0; index < lines.size(); index++) {
            String line = stripComment(lines.get(index));
            if (line.trim().equals(YAML_DOCUMENT_SEPARATOR)) {
                path.clear();
                documentEnds.add(properties.size());
                markProfileDocument(properties.subList(documentStart, properties.size()), profileLines);
                documentStart = properties.size();
                continue;
            }

            Matcher matcher = YAML_LINE.matcher(line);
            if (!matcher.matches()) {
                continue;
            }

            int indent = matcher.group(1).length();
            while (!path.isEmpty() && path.peekLast().indent() >= indent) {
                path.removeLast();
            }

            String name = matcher.group(2).trim();
            String value = matcher.group(3) == null ? "" : unquote(matcher.group(3).trim());
            if (value.isEmpty() || YAML_BLOCK_MARKERS.contains(value)) {
                path.addLast(new YamlKey(indent, name));
            } else {
                properties.add(new ConfigProperty(fullKey(path, name), value, index + 1));
            }
        }
        documentEnds.add(properties.size());
        markProfileDocument(properties.subList(documentStart, properties.size()), profileLines);
        return properties;
    }

    private String fullKey(Deque<YamlKey> path, String name) {
        StringBuilder key = new StringBuilder();
        for (Iterator<YamlKey> iterator = path.iterator(); iterator.hasNext(); ) {
            key.append(iterator.next().name()).append('.');
        }
        return key.append(name).toString();
    }

    // Комментарий в YAML начинается с # в начале строки либо после пробела
    private String stripComment(String line) {
        int comment = commentOffset(line, true);
        return comment < 0 ? line : line.substring(0, comment);
    }

    private String unquote(String value) {
        boolean quoted = value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'")));
        return quoted ? value.substring(1, value.length() - 1) : value;
    }
}
