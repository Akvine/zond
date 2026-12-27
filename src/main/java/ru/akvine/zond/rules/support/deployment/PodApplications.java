package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.files.SpringVersions.Version;
import ru.akvine.zond.rules.support.binding.BootModules;
import ru.akvine.zond.rules.support.binding.ProfileSettings;
import ru.akvine.zond.rules.support.binding.ProfileSettings.Value;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Связь между конфигурацией Spring и контейнером должна быть однозначной в данном модуле. */
public final class PodApplications {
    private static final String APP_NAME = "spring.application.name";
    private static final String ACTIVE = "spring.profiles.active";

    private final Map<String, Set<Service>> names = new HashMap<>();
    private final Map<Path, Service> services = new LinkedHashMap<>();
    private final BootModules modules;

    public static final class Service {
        private final Path file;
        private final Map<String, ProfileSettings> profiles = new LinkedHashMap<>();

        private Service(Path file) {
            this.file = file;
        }

        private List<ProfileSettings> active(Map<String, String> env) {
            String selected = env.get(normalized(ACTIVE));
            if (selected == null && profiles.containsKey("")) {
                selected = profiles.get("").get(ACTIVE).map(Value::raw).orElse("");
            }
            if (selected == null || selected.isBlank()) {
                return profiles.size() == 1 && !profiles.containsKey("") ? List.of() : List.copyOf(profiles.values());
            }
            if (profiles.containsKey(selected)) {
                return List.of(profiles.get(selected));
            }
            if (profiles.size() == 1 && profiles.containsKey("") && !ConfigFile.isNonProductionProfile(selected)) {
                return List.of(profiles.get(""));
            }
            return List.of();
        }
    }

    public record Settings(List<ProfileSettings> profiles, Map<String, String> overrides, Optional<Version> boot) {
        private static final String UNKNOWN = "<unresolved>";

        public Optional<String> setting(String key, String fallback) {
            String override = overrides.get(normalized(key));
            if (override != null) {
                return literal(override);
            }
            String result = null;
            for (ProfileSettings group : profiles) {
                String value = group.get(key).map(Value::raw).orElse(fallback);
                if (result != null && !result.equals(value)) {
                    return Optional.empty();
                }
                result = value;
            }
            return literal(result == null ? fallback : result);
        }

        public boolean matches(String key, String expected) {
            return setting(key, "").filter(expected::equalsIgnoreCase).isPresent();
        }

        public boolean declared(String key) {
            return overrides.containsKey(normalized(key)) || profiles.stream().anyMatch(group -> group.get(key).isPresent());
        }

        public Optional<List<String>> values(String key) {
            if (declared(key)) {
                return setting(key, "").map(value -> Arrays.stream(value.split(",")).map(String::strip).toList());
            }
            List<String> result = new ArrayList<>();
            for (int i = 0; i < 256; i++) {
                String element = key + "[" + i + "]";
                if (!declared(element)) {
                    return Optional.of(result);
                }
                Optional<String> value = setting(element, "");
                if (value.isEmpty() || value.get().isEmpty()) {
                    return Optional.empty();
                }
                result.add(value.get());
            }
            return Optional.empty();
        }

        private Optional<String> literal(String value) {
            if (value.equals(UNKNOWN) || value.contains("$") || value.contains("{{") || value.contains("@")) {
                return Optional.empty();
            }
            return Optional.of(value);
        }
    }

    public PodApplications(ScanContext context) {
        modules = BootModules.of(context);
        Set<Path> production = new HashSet<>();
        for (ConfigFile file : context.configFiles()) {
            if (!file.isNonProduction() && ConfigKeys.baseName(file.path()).equals("application")) {
                production.add(file.path());
            }
        }
        for (ProfileSettings group : ProfileSettings.of(context)) {
            if (!group.profile().isEmpty() && ConfigFile.isNonProductionProfile(group.profile())) {
                continue;
            }
            Value first = group.overrides().values().stream().findFirst().orElse(null);
            if (first == null || !production.contains(first.file())) {
                continue;
            }
            Path directory = first.file().toAbsolutePath().normalize().getParent();
            Service service = services.computeIfAbsent(directory, path -> new Service(first.file()));
            service.profiles.put(group.profile(), group);
            group.get(APP_NAME).map(Value::raw).filter(value -> !value.isBlank())
                    .ifPresent(value -> names.computeIfAbsent(value, key -> new HashSet<>()).add(service));
        }
    }

    public Optional<Settings> forContainer(Kubernetes.Workload workload, YamlNode container, boolean onlyWorkload) {
        Map<String, String> env = overrides(container);
        if (env.containsKey("springapplicationjson") || !container.get("envFrom").items().isEmpty()) {
            return Optional.empty();
        }
        String explicitName = env.get(normalized(APP_NAME));
        String name = container.get("name").text();
        Set<Service> matches = names.getOrDefault(explicitName != null ? explicitName : name, Set.of());
        if (matches.isEmpty() && explicitName == null && workload.containers().size() == 1) {
            matches = names.getOrDefault(workload.name(), Set.of());
            if (matches.isEmpty()) {
                String label = workload.template().get("metadata").get("labels").get("app.kubernetes.io/name").text();
                matches = names.getOrDefault(label, Set.of());
            }
        }
        if (matches.isEmpty() && onlyWorkload && names.isEmpty() && services.size() == 1
                && workload.containers().size() == 1) {
            matches = Set.of(services.values().iterator().next());
        }
        if (matches.isEmpty() && services.isEmpty()) {
            return Optional.of(new Settings(List.of(), env, Optional.empty()));
        }
        if (matches.size() != 1) {
            return Optional.empty();
        }
        Service service = matches.iterator().next();
        List<ProfileSettings> active = service.active(env);
        if (active.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Settings(active, env, modules.version(service.file)));
    }

    private static String normalized(String value) {
        return ConfigKeys.normalize(value).replace(".", "");
    }

    private Map<String, String> overrides(YamlNode container) {
        Map<String, String> settings = new HashMap<>();
        for (YamlNode env : container.get("env").items()) {
            String name = normalized(env.get("name").text());
            String value = env.get("value").text();
            if (name.startsWith("spring") || name.startsWith("management") || name.startsWith("server")) {
                settings.put(name, env.get("valueFrom").exists() ? Settings.UNKNOWN : value);
            }
        }
        for (String section : List.of("command", "args")) {
            for (YamlNode arg : container.get(section).items()) {
                String option = arg.text();
                int separator = option.indexOf('=');
                if (separator > 2 && (option.startsWith("--") || option.startsWith("-D"))) {
                    settings.put(normalized(option.substring(2, separator)), option.substring(separator + 1));
                }
            }
        }
        return settings;
    }
}
