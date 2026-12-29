package ru.akvine.zond.rules.support.binding;

import org.springframework.boot.context.properties.source.ConfigurationPropertyName;

import java.util.HashSet;
import java.util.Set;

/** Точная запись JDK Properties и альтернативные написания для запроса Spring в канонической форме. */
public final class PropertyReadNames {
    private final Set<String> exact = new HashSet<>();
    private final Set<ConfigurationPropertyName> relaxed = new HashSet<>();

    public void add(String key, boolean spring) {
        ConfigurationPropertyName canonical = spring ? ConfigurationPropertyName.ofIfValid(key) : null;
        if (canonical == null) {
            exact.add(key);
        } else {
            relaxed.add(canonical);
        }
    }

    public boolean contains(String raw) {
        return exact.contains(raw) || !relaxed.isEmpty() && relaxed.contains(PropertyDefinitions.adapt(raw));
    }
}
