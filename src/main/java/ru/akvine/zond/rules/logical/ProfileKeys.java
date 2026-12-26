package ru.akvine.zond.rules.logical;

import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.files.ConfigSections.Section;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Объединение документов одного набора application* с учётом общих и подключаемых профилей. */
public final class ProfileKeys {
    private static final Pattern INCLUDE = Pattern.compile("spring\\.profiles\\.include(?:\\[\\d+])?");
    private static final Pattern SEPARATOR = Pattern.compile("\\s*,\\s*");
    private final Map<String, Section> locations = new LinkedHashMap<>();
    private final Map<String, Set<String>> profiles = new LinkedHashMap<>();
    private final Map<String, String> candidates = new LinkedHashMap<>();
    private final Set<String> common = new HashSet<>();
    private final Set<String> included = new LinkedHashSet<>();
    private final ProfileReaders readers;
    private final boolean framework;

    public record Missing(Section target, Set<String> keys) {
    }

    public ProfileKeys(ProfileReaders readers, boolean framework) {
        this.readers = readers;
        this.framework = framework;
    }

    public void add(Section section) {
        if (section.profile().isEmpty()) {
            common.addAll(section.keys().keySet());
            for (Map.Entry<String, ConfigProperty> property : section.keys().entrySet()) {
                if (INCLUDE.matcher(property.getKey()).matches()) {
                    String value = property.getValue().value().trim();
                    if (!value.contains("${")) {
                        included.addAll(List.of(SEPARATOR.split(value)));
                    }
                }
            }
            return;
        }
        String profile = section.profile();
        locations.putIfAbsent(profile, section);
        Set<String> keys = profiles.computeIfAbsent(profile, other -> new HashSet<>());
        for (Map.Entry<String, ConfigProperty> entry : section.keys().entrySet()) {
            String name = entry.getKey();
            String original = entry.getValue().key();
            keys.add(name);
            if ((framework || !ConfigKeys.isFramework(original)) && !readers.testOnly(profile, name)) {
                candidates.putIfAbsent(name, original);
            }
        }
    }

    public List<Missing> missing() {
        Set<String> inherited = new HashSet<>(common);
        for (String shared : included) {
            inherited.addAll(profiles.getOrDefault(shared, Set.of()));
        }
        if (profiles.keySet().stream().filter(name -> !included.contains(name)).limit(2).count() < 2) {
            return List.of();
        }
        List<Missing> missing = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : profiles.entrySet()) {
            if (included.contains(entry.getKey())) {
                continue;
            }
            Set<String> absent = new TreeSet<>();
            for (Map.Entry<String, String> property : candidates.entrySet()) {
                if (!inherited.contains(property.getKey()) && !entry.getValue().contains(property.getKey())) {
                    absent.add(property.getValue());
                }
            }
            if (!absent.isEmpty()) {
                missing.add(new Missing(locations.get(entry.getKey()), absent));
            }
        }
        return missing;
    }
}
