package ru.akvine.zond.rules.support.binding;

import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.files.ConfigSections;
import ru.akvine.zond.rules.support.Review;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Общие параметры и один профиль в одном каталоге. Базовые значения общие, копий на каждый профиль нет. */
public record ProfileSettings(String profile, Map<String, Value> base, Map<String, Value> overrides) {
    public record Value(Path file, ConfigProperty property) {
        public void report(Review scan, String detail) {
            scan.report(file, property.line(), "Свойство " + property.key() + ". " + detail);
        }

        public String raw() {
            return property.value() == null ? "" : property.value().trim();
        }
    }

    public static List<ProfileSettings> of(ScanContext context) {
        return context.indexes().module(Index.class, () -> new Index(context)).groups;
    }

    public Optional<Value> get(String key) {
        String normalized = ConfigKeys.normalize(key);
        return Optional.ofNullable(overrides.getOrDefault(normalized, base.get(normalized)));
    }

    public boolean explicit(String key) {
        return overrides.containsKey(ConfigKeys.normalize(key));
    }

    public boolean changes(String... keys) {
        if (profile.isEmpty()) {
            return true;
        }
        for (String key : keys) {
            if (explicit(key)) {
                return true;
            }
        }
        return false;
    }

    public static final class Index {
        private final List<ProfileSettings> groups;

        private Index(ScanContext context) {
            ConfigSections index = ConfigSections.of(context);
            Map<Path, Map<String, List<ConfigSections.Section>>> files = new LinkedHashMap<>();
            for (ConfigFile file : context.configFiles()) {
                Path family = file.path().toAbsolutePath().normalize().resolveSibling(ConfigKeys.baseName(file.path()));
                for (ConfigSections.Section section : index.sections(file)) {
                    files.computeIfAbsent(family, ignored -> new LinkedHashMap<>())
                            .computeIfAbsent(section.profile(), ignored -> new ArrayList<>()).add(section);
                }
            }
            List<ProfileSettings> result = new ArrayList<>();
            for (Map<String, List<ConfigSections.Section>> family : files.values()) {
                Map<String, Value> common = merge(family.getOrDefault("", List.of()));
                family.forEach((name, sections) -> result.add(name.isEmpty()
                        ? new ProfileSettings(name, Map.of(), common)
                        : new ProfileSettings(name, common, merge(sections))));
            }
            groups = List.copyOf(result);
        }

        private Map<String, Value> merge(List<ConfigSections.Section> sections) {
            Map<String, Value> values = new LinkedHashMap<>();
            for (ConfigSections.Section section : sections) {
                section.keys().forEach((key, property) -> {
                    Value before = values.get(key);
                    if (before == null || precedence(section) >= precedence(before.file())) {
                        values.put(key, new Value(section.file().path(), property));
                    }
                });
            }
            return Collections.unmodifiableMap(values);
        }

        private int precedence(ConfigSections.Section section) {
            return precedence(section.file().path());
        }

        private int precedence(Path file) {
            String name = file.getFileName().toString();
            int priority = name.endsWith(".properties") ? 2 : name.endsWith(".yaml") ? 1 : 0;
            return ConfigKeys.profile(file).isEmpty() ? priority : 3 + priority;
        }
    }
}
