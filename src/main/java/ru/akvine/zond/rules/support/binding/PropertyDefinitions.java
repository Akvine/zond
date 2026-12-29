package ru.akvine.zond.rules.support.binding;

import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.support.Modules;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Поиск ключей для Environment и подстановок в @Value. Только канонический запрос допускает
 * relaxed binding. Вложенное свойство не создаёт строкового значения у родительского ключа.
 */
public final class PropertyDefinitions {
    private final Map<String, List<ConfigFile>> exact = new HashMap<>();
    private final Map<ConfigurationPropertyName, List<ConfigFile>> relaxed = new HashMap<>();
    private final Modules modules;
    private final boolean empty;

    public PropertyDefinitions(List<ConfigFile> files, Modules modules) {
        this.modules = modules;
        this.empty = files.isEmpty();
        for (ConfigFile file : files) {
            for (ConfigProperty property : file.properties()) {
                String key = property.key();
                ConfigurationPropertyName name = adapt(key);
                if (name != null) {
                    register(relaxed, name, file);
                }
                if (name == null || !ConfigurationPropertyName.isValid(key)) {
                    register(exact, key, file);
                }
            }
        }
    }

    public static PropertyDefinitions of(ScanContext context) {
        return context.indexes().module(PropertyDefinitions.class,
                () -> new PropertyDefinitions(context.configFiles(), Modules.of(context.sources())));
    }

    public static ConfigurationPropertyName adapt(String key) {
        try {
            return ConfigurationPropertyName.adapt(key, '.');
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    public static <K> void register(Map<K, List<ConfigFile>> index, K key, ConfigFile file) {
        List<ConfigFile> files = index.computeIfAbsent(key, ignored -> new ArrayList<>());
        if (files.isEmpty() || files.getLast() != file) {
            files.add(file);
        }
    }

    public boolean isEmpty() {
        return empty;
    }

    public List<ConfigFile> files(String key, Path reader) {
        ConfigurationPropertyName name = ConfigurationPropertyName.ofIfValid(key);
        List<ConfigFile> candidates = name == null ? exact.get(key) : relaxed.get(name);
        if (candidates == null) {
            return List.of();
        }
        if (reader == null || !modules.hasSeveralApplications()) {
            return List.copyOf(candidates);
        }
        return candidates.stream().filter(file -> !modules.areSeparate(reader, file.path())).toList();
    }

    public static boolean matches(String key, String defined) {
        if (key.equals(defined)) {
            return true;
        }
        ConfigurationPropertyName name = ConfigurationPropertyName.ofIfValid(key);
        return name != null && name.equals(adapt(defined));
    }
}
