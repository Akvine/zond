package ru.akvine.zond.rules.performance;

import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.Deployments;
import ru.akvine.zond.rules.files.TextFiles;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/** Связь между конфигурацией в поставке и файлом, который Helm подключает дополнительно. */
public final class SpringConfigOrigins {
    private static final Pattern EXTRA_CONFIG = Pattern.compile(
            "(?i)\\bspring[._-]config[._-]additional[._-]?location\\b[\"']?\\s*[:=]\\s*[^#]*[/\\\\]application\\.(?:properties|ya?ml)\\b");

    // Основной файл настроек, без профиля: application.properties, application.yml
    private static final Pattern MAIN_CONFIG = Pattern.compile("^application\\.(properties|yml|yaml)$");


    private SpringConfigOrigins() {
    }

    public static boolean isMain(ConfigFile file) {
        return MAIN_CONFIG.matcher(file.path().getFileName().toString()).matches();
    }

    public static Optional<ConfigFile> packagedFile(ScanContext context) {
        List<ConfigFile> candidates = context.configFiles().stream()
                .filter(SpringConfigOrigins::isMain)
                .filter(file -> !file.isNonProduction() && file.path().getParent() != null
                        && file.path().getParent().endsWith(Path.of("src", "main", "resources")))
                .limit(2)
                .toList();
        return candidates.size() == 1 ? Optional.of(candidates.getFirst()) : Optional.empty();
    }

    public static boolean isAdditionalFile(Path config, ScanContext context) {
        Path directory = config.getParent();
        if (directory == null || directory.getFileName() == null || directory.getParent() == null
                || !directory.getFileName().toString().equals("files")) {
            return false;
        }
        String name = config.getFileName().toString().toLowerCase(Locale.ROOT);
        return context.textFiles().stream()
                .filter(TextFiles::isHelmValues)
                .filter(file -> directory.getParent().equals(file.path().getParent())
                        && !Deployments.isDevelopment(file.path()))
                .flatMap(file -> Deployments.lines(file).stream())
                .map(Deployments.Line::text)
                .anyMatch(line -> EXTRA_CONFIG.matcher(line).find() && line.toLowerCase(Locale.ROOT).contains(name));
    }
}
