package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlParser;

import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Файлы docker-compose: сервисы и их настройки
 */
public final class ComposeFiles {
    private static final String SERVICES = "services";
    private static final String ENVIRONMENT = "environment";
    private static final char ASSIGNMENT = '=';

    private ComposeFiles() {
    }

    public static Index of(ScanContext context) {
        return context.indexes().module(Index.class, () -> new Index(context));
    }

    public record Model(TextFile file, List<YamlNode> documents, Map<String, YamlNode> services,
                        boolean standalone) {
    }

    public static final class Index {
        private static final Pattern MAIN = Pattern.compile("(?:docker-)?compose\\.ya?ml");
        private static final Pattern OVERRIDE = Pattern.compile("(?:docker-)?compose\\.override\\.ya?ml");
        private final Map<Path, Model> files = new LinkedHashMap<>();

        private Index(ScanContext context) {
            Set<Path> overrides = new HashSet<>();
            for (TextFile file : context.textFiles()) {
                if (TextFiles.isCompose(file) && OVERRIDE.matcher(name(file)).matches()) {
                    overrides.add(file.path().getParent());
                }
            }
            for (TextFile file : context.textFiles()) {
                if (!TextFiles.isCompose(file)) {
                    continue;
                }
                List<YamlNode> documents = YamlParser.parse(file.lines()).orElse(List.of());
                boolean standalone = MAIN.matcher(name(file)).matches() && !overrides.contains(file.path().getParent())
                        && documents.size() == 1 && !documents.getFirst().get("include").exists();
                files.put(file.path(), new Model(file, List.copyOf(documents), collect(documents), standalone));
            }
        }

        public List<Model> models() {
            return List.copyOf(files.values());
        }

        public Map<String, YamlNode> services(TextFile file) {
            Model model = files.get(file.path());
            return model == null ? Map.of() : model.services();
        }

        private String name(TextFile file) {
            return file.path().getFileName().toString().toLowerCase(Locale.ROOT);
        }
    }

    public static Map<String, YamlNode> services(TextFile file) {
        return TextFiles.isCompose(file) ? collect(YamlParser.parse(file.lines()).orElse(List.of())) : Map.of();
    }

    public static Map<String, YamlNode> services(TextFile file, ScanContext context) {
        return TextFiles.isCompose(file) ? of(context).services(file) : Map.of();
    }

    private static Map<String, YamlNode> collect(List<YamlNode> documents) {
        Map<String, YamlNode> services = new LinkedHashMap<>();
        for (YamlNode document : documents) {
            services.putAll(document.get(SERVICES).entries());
        }
        return Collections.unmodifiableMap(services);
    }

    /**
     * @return переменные окружения сервиса: записанные и словарем (KEY: value), и списком (- KEY=value).
     * Значение каждой - узел с текстом и строкой файла
     */
    public static Map<String, YamlNode> environment(YamlNode service) {
        YamlNode environment = service.get(ENVIRONMENT);
        Map<String, YamlNode> variables = new LinkedHashMap<>(environment.entries());
        for (YamlNode item : environment.items()) {
            int assignment = item.text().indexOf(ASSIGNMENT);
            if (assignment > 0) {
                variables.put(item.text().substring(0, assignment), item);
            }
        }
        return variables;
    }

    /**
     * @return значение переменной: у записи списком - часть после "="
     */
    public static String valueOf(String name, YamlNode variable) {
        String text = variable.text();
        return text.startsWith(name + ASSIGNMENT) ? text.substring(name.length() + 1) : text;
    }
}
