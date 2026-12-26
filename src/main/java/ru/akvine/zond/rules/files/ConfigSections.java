package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Один набор ключей на профиль и файл, даже когда несколько документов задают один профиль. */
public final class ConfigSections {
    private static final Pattern SIMPLE_PROFILE = Pattern.compile("[\\p{L}\\p{N}_.+@-]+");
    private static final Pattern SELECTOR = Pattern.compile("spring\\.(?:config\\.activate\\.onprofile|profiles)(?:\\[\\d+])?");
    private static final Pattern ALTERNATIVES = Pattern.compile("\\s*[,|]\\s*");
    private final Map<Path, List<Section>> byFile = new LinkedHashMap<>();
    private final Map<FileProfile, List<Section>> byProfile = new LinkedHashMap<>();

    public record FileProfile(Path stem, String profile) {
    }

    public record Section(ConfigFile file, String profile, int line, Map<String, ConfigProperty> keys) {
        public Section {
            keys = Collections.unmodifiableMap(new LinkedHashMap<>(keys));
        }

        public boolean properties() {
            return file.path().getFileName().toString().endsWith(".properties");
        }
    }

    public ConfigSections(List<ConfigFile> files) {
        for (ConfigFile file : files) {
            List<Section> sections = split(file);
            byFile.put(file.path(), sections);
            Path stem = stem(file.path());
            for (Section section : sections) {
                FileProfile key = new FileProfile(stem, section.profile());
                byProfile.computeIfAbsent(key, ignored -> new ArrayList<>()).add(section);
            }
        }
        byProfile.replaceAll((key, sections) -> List.copyOf(sections));
    }

    public static ConfigSections of(ScanContext context) {
        return context.indexes().module(ConfigSections.class, () -> new ConfigSections(context.configFiles()));
    }

    public List<Section> sections(ConfigFile file) {
        return byFile.getOrDefault(file.path(), List.of());
    }

    public List<List<Section>> matchingFiles() {
        return byProfile.values().stream().filter(files -> files.size() > 1).toList();
    }

    private Path stem(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return file.toAbsolutePath().normalize().resolveSibling(dot < 0 ? name : name.substring(0, dot));
    }

    private List<Section> split(ConfigFile file) {
        String filenameProfile = ConfigKeys.profile(file.path());
        if (file.properties().isEmpty()) {
            return List.of(new Section(file, filenameProfile, 1, Map.of()));
        }
        Map<String, Map<String, ConfigProperty>> keys = new LinkedHashMap<>();
        Map<String, Integer> lines = new LinkedHashMap<>();
        for (List<ConfigProperty> document : file.documents()) {
            Set<String> profiles = profiles(document, filenameProfile);
            for (String profile : profiles) {
                Map<String, ConfigProperty> settings = keys.computeIfAbsent(profile, ignored -> new LinkedHashMap<>());
                int line = filenameProfile.isEmpty() && !profile.isEmpty() ? document.getFirst().line() : 1;
                lines.putIfAbsent(profile, line);
                for (ConfigProperty property : document) {
                    String normalized = ConfigKeys.normalize(property.key());
                    if (!SELECTOR.matcher(normalized).matches()) {
                        settings.put(normalized, property);
                    }
                }
            }
        }
        return keys.entrySet().stream().map(entry -> new Section(file, entry.getKey(),
                lines.get(entry.getKey()), entry.getValue())).toList();
    }

    private Set<String> profiles(List<ConfigProperty> document, String filenameProfile) {
        Set<String> active = new LinkedHashSet<>();
        for (ConfigProperty property : document) {
            String key = ConfigKeys.normalize(property.key());
            if (key.equals("spring.config.activate.oncloudplatform")) {
                return Set.of();
            }
            if (!SELECTOR.matcher(key).matches()) {
                continue;
            }
            for (String name : ALTERNATIVES.split(property.value().trim(), -1)) {
                if (!SIMPLE_PROFILE.matcher(name).matches()) {
                    // Условие с отрицанием, конъюнкцией или переменной нельзя считать общим для всех профилей.
                    return Set.of();
                }
                active.add(name);
            }
        }
        if (active.isEmpty()) {
            return Set.of(filenameProfile);
        }
        if (filenameProfile.isEmpty()) {
            return active;
        }
        return active.contains(filenameProfile) ? Set.of(filenameProfile) : Set.of();
    }
}
