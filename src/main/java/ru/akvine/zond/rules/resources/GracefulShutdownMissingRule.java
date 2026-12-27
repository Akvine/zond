package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.BuildFiles;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.files.TextFiles;
import ru.akvine.zond.rules.support.binding.BootModules;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Component
public class GracefulShutdownMissingRule extends AbstractContextRule {
    private static final String SHUTDOWN = "server.shutdown";
    private static final String CONSEQUENCE =
            "При перезапуске могут прерваться запросы, которые приложение уже выполняет.";
    private static final Set<String> WEB_STARTERS = Set.of("spring-boot-starter-web",
            "spring-boot-starter-webmvc", "spring-boot-starter-webflux");

    @Override
    public String code() {
        return RuleCodes.GRACEFUL_SHUTDOWN_MISSING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сверяет настройки и файлы сборки и ищет веб-приложение без плавной остановки (server.shutdown=graceful)";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        Map<Path, TextFile> builds = new LinkedHashMap<>();
        for (TextFile file : context.textFiles()) {
            if (TextFiles.isPom(file) || TextFiles.isGradle(file)) {
                builds.putIfAbsent(file.path().toAbsolutePath().normalize().getParent(), file);
            }
        }
        Map<Path, List<ConfigFile>> groups = new LinkedHashMap<>();
        for (ConfigFile file : context.configFiles()) {
            if (file.isNonProduction() || !ConfigKeys.baseName(file.path()).equals("application")) {
                continue;
            }
            Path directory = file.path().toAbsolutePath().normalize().getParent();
            while (directory != null && !builds.containsKey(directory)) {
                directory = directory.getParent();
            }
            groups.computeIfAbsent(directory, ignored -> new ArrayList<>()).add(file);
        }
        for (Map.Entry<Path, TextFile> build : builds.entrySet()) {
            TextFile file = build.getValue();
            if (webStarter(file, context)) {
                inspect(context, file, groups.getOrDefault(build.getKey(), List.of()), violations);
            }
        }
        if (builds.isEmpty()) {
            explicit(groups.getOrDefault(null, List.of()), violations);
        }
        return violations;
    }

    private boolean webStarter(TextFile file, ScanContext context) {
        return BuildFiles.dependencies(file, context).stream().anyMatch(dep -> !dep.managed() && !dep.isTestOnly()
                && dep.group().equals("org.springframework.boot") && WEB_STARTERS.contains(dep.artifact()));
    }

    private void inspect(ScanContext context, TextFile build, List<ConfigFile> configs, List<Violation> violations) {
        if (configs.stream().anyMatch(this::webDisabled) || explicit(configs, violations)) {
            return;
        }
        BootModules.of(context).declaration(build.path()).filter(found -> found.version().isAtLeast(2, 3, 0)
                && !found.version().isAtLeast(3, 4, 0)).ifPresent(found -> {
            String message = "Веб-приложение на Spring Boot " + found.version().major() + "." + found.version().minor()
                    + " использует immediate по умолчанию. " + CONSEQUENCE
                    + " Проверьте server.shutdown=graceful и spring.lifecycle.timeout-per-shutdown-phase";
            Optional<ConfigFile> main = configs.stream().filter(file -> ConfigKeys.profile(file.path()).isEmpty())
                    .findFirst();
            violations.add(main.map(file -> violation(file.path(), message))
                    .orElseGet(() -> violation(build.path(), found.file().path().equals(build.path()) ? found.line() : 1,
                            message)));
        });
    }

    private boolean webDisabled(ConfigFile file) {
        return ConfigKeys.profile(file.path()).isEmpty() && file.productionValues("spring.main.web-application-type")
                .stream().anyMatch(setting -> "none".equalsIgnoreCase(setting.value().trim()));
    }

    private boolean explicit(List<ConfigFile> configs, List<Violation> violations) {
        boolean declared = false;
        for (ConfigFile file : configs) {
            for (ConfigProperty mode : file.productionValues(SHUTDOWN)) {
                declared = true;
                if ("immediate".equalsIgnoreCase(mode.value().trim())) {
                    violations.add(violation(file.path(), mode.line(),
                            "Плавная остановка отключена (server.shutdown=immediate). " + CONSEQUENCE
                                    + " Задайте server.shutdown=graceful").withConfidence(Confidence.CONFIRMED));
                }
            }
        }
        return declared;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.RESOURCE;
    }
}
