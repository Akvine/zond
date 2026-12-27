package ru.akvine.zond.rules.support.deployment;

import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.convert.ConversionException;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.binding.BootModules;
import ru.akvine.zond.rules.support.binding.ProfileSettings;
import ru.akvine.zond.rules.support.binding.ProfileSettings.Value;
import ru.akvine.zond.rules.support.deployment.PodApplications.Settings;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Связывает параметры Actuator и Spring Lifecycle с пробами и сроком завершения конкретного контейнера. */
public final class ActuatorChecks {
    public enum Kind {
        PURPOSE, EXTERNAL, DISABLED, PORT, PATH, ALIAS, SHUTDOWN
    }

    private static final String HEALTH = "management.endpoint.health.";
    private static final String GROUPS = HEALTH + "group.";
    private static final String INCLUDE = GROUPS + "liveness.include";
    private static final String EXCLUDE = GROUPS + "liveness.exclude";
    private static final String TIMEOUT = "spring.lifecycle.timeout-per-shutdown-phase";
    private static final String SHUTDOWN = "server.shutdown";
    private static final Set<String> EXTERNAL = Set.of("db", "redis", "mongo", "cassandra", "rabbit", "jms",
            "r2dbc", "elasticsearch", "neo4j", "ldap", "couchbase", "mail", "solr", "couchbaseReactive");
    private final FileFindings<Kind> findings = new FileFindings<>(Kind.class);

    private ActuatorChecks(ScanContext context) {
        BootModules versions = BootModules.of(context);
        for (ProfileSettings group : ProfileSettings.of(context)) {
            configuration(group, versions);
        }
        Kubernetes.Index index = Kubernetes.of(context);
        Map<Kubernetes.Workload, Path> deployments = new LinkedHashMap<>();
        for (TextFile file : context.textFiles()) {
            if (file.type() == TextFileType.KUBERNETES) {
                for (Kubernetes.Workload workload : index.workloads(file)) {
                    YamlNode replicas = workload.document().get("spec").get("replicas");
                    if (KubeFields.integer(replicas).orElse(1) > 0) {
                        deployments.put(workload, file.path());
                    }
                }
            }
        }
        if (deployments.isEmpty()) {
            return;
        }
        PodApplications applications = new PodApplications(context);
        deployments.forEach((workload, file) -> {
            for (YamlNode container : workload.containers()) {
                applications.forContainer(workload, container, deployments.size() == 1)
                        .ifPresent(settings -> inspect(file, workload, container, settings));
            }
        });
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        ActuatorChecks checks = context.indexes().module(ActuatorChecks.class, () -> new ActuatorChecks(context));
        checks.findings.report(scan, kind);
    }

    private void configuration(ProfileSettings group, BootModules versions) {
        if (!group.profile().isEmpty() && ConfigFile.isNonProductionProfile(group.profile())) {
            return;
        }
        for (Map.Entry<String, Value> entry : group.overrides().entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith(GROUPS)) {
                continue;
            }
            Value value = entry.getValue();
            if (!ConfigKeys.baseName(value.file()).equals("application") || TestPaths.isTest(value.file())) {
                continue;
            }
            if (key.endsWith(".additionalpath")) {
                if (!value.raw().contains("$") && !value.raw().contains("@")
                        && versions.version(value.file()).map(v -> v.isAtLeast(2, 6, 0)).orElse(true)
                        && !ActuatorPaths.validAlias(value.raw())) {
                    findings.add(Kind.ALIAS, value.file(), value.property().line(), "Укажите адрес вида server:/livez"
                            + " или management:/readyz с одним сегментом пути");
                }
            } else if (key.equals(INCLUDE) || key.startsWith(INCLUDE + "[")) {
                external(group, value);
            }
        }
    }

    private void external(ProfileSettings group, Value include) {
        Settings settings = new Settings(List.of(group), Map.of(), Optional.empty());
        if (settings.matches(HEALTH + "enabled", "false")) {
            return;
        }
        Optional<List<String>> excluded = settings.values(EXCLUDE);
        if (excluded.isEmpty() || excluded.get().contains("*")) {
            return;
        }
        for (String token : include.raw().split(",")) {
            String dependency = token.trim().split("/", 2)[0];
            if (EXTERNAL.contains(dependency) && !excluded.get().contains(dependency)
                    && !settings.matches("management.health." + dependency + ".enabled", "false")) {
                findings.add(Kind.EXTERNAL, include.file(), include.property().line(),
                        "В группу liveness входит " + dependency + ". Недоступность зависимости может вызвать"
                                + " перезапуск всех реплик. Оцените перенос проверки в readiness");
                return;
            }
        }
    }

    private void inspect(Path file, Kubernetes.Workload workload, YamlNode container, Settings settings) {
        if (workload.isLongRunning() || workload.kind().equals("Pod")) {
            shutdown(file, workload, container, settings);
        }
        ActuatorPaths routes = new ActuatorPaths(settings);
        for (String key : List.of("livenessProbe", "readinessProbe", "startupProbe")) {
            YamlNode action = container.get(key).get("httpGet");
            if (!action.isMap() || !action.get("host").text().isEmpty()) {
                continue;
            }
            YamlNode path = action.get("path");
            routes.match(path.text()).ifPresent(route -> compare(file, key, container, action, route));
        }
    }

    private void compare(Path file, String probe, YamlNode container, YamlNode action, ActuatorPaths.Route route) {
        String label = container.get("name").text() + " " + probe;
        YamlNode path = action.get("path");
        if (route.disabled()) {
            findings.add(Kind.DISABLED, file, path, label + " использует группу " + route.group()
                    + ", недоступную по HTTP при заданных параметрах Actuator");
        } else if (route.mismatch()) {
            findings.add(Kind.PATH, file, path, label + " указан для стандартного пути, но настройки Spring задают "
                    + route.path());
        } else if (!probe.equals("startupProbe") && !probe.equals(route.group() + "Probe")) {
            findings.add(Kind.PURPOSE, file, path, label + " использует группу " + route.group()
                    + ". Разделите допуск трафика и перезапуск процесса");
        }
        YamlNode port = action.get("port");
        long number = KubeFields.port(container, port).orElse(0);
        if (!route.disabled() && route.port() > 0 && route.port() <= 65535 && number > 0 && number != route.port()) {
            findings.add(Kind.PORT, file, port, label + " отправляется на порт " + number
                    + ", группа Actuator доступна на порту " + route.port());
        }
    }

    private void shutdown(Path file, Kubernetes.Workload workload, YamlNode container, Settings settings) {
        Optional<String> mode = settings.setting(SHUTDOWN, "");
        if (mode.isEmpty() || mode.get().equalsIgnoreCase("immediate")) {
            return;
        }
        boolean defaultGraceful = settings.boot().map(v -> v.isAtLeast(3, 4, 0)).orElse(false);
        if (!settings.declared(TIMEOUT) && !mode.get().equalsIgnoreCase("graceful")
                && (!defaultGraceful || !settings.declared("server.port"))) {
            return;
        }
        Optional<String> raw = settings.setting(TIMEOUT, "30s");
        if (raw.isEmpty()) {
            return;
        }
        long millis;
        try {
            Duration duration = ApplicationConversionService.getSharedInstance().convert(raw.get(), Duration.class);
            millis = duration == null ? 0 : duration.toMillis();
        } catch (ConversionException | ArithmeticException invalid) {
            return;
        }
        if (millis <= 0) {
            return;
        }
        TerminationWindow.of(workload.podSpec(), container).filter(window -> !window.exhausted())
                .filter(window -> window.remainingMillis().compareTo(BigDecimal.valueOf(millis)) < 0)
                .ifPresent(window -> findings.add(Kind.SHUTDOWN, file, window.grace(), workload.name()
                        + " отводит " + window.seconds() + " с на завершение, в том числе " + window.delay()
                        + " с на preStop. Для " + container.get("name").text() + " остаётся "
                        + window.remainingMillis().stripTrailingZeros().toPlainString()
                        + " мс при таймауте фазы Spring " + millis + " мс"));
    }
}
