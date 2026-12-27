package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.parsers.YamlNode;

import java.net.URI;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Разрешаем только ссылки JSON Pointer внутри того же документа. Файлы и сеть по значению $ref не читаем. */
public final class ApiPointers {
    private static final int MAX_POINTER = 4096;
    private static final int MAX_LINKS = 40;
    private static final int MAX_CACHED = 4096;
    private final Map<String, YamlNode> cache = new ConcurrentHashMap<>();
    private final YamlNode document;

    public ApiPointers(YamlNode document) {
        this.document = document;
    }

    /** Неизвестный или внешний адрес не является доказательством пропущенного компонента. */
    public boolean missing(String reference) {
        return local(reference).filter(pointer -> !node(pointer).exists()).isPresent();
    }

    public YamlNode resolve(YamlNode source) {
        if (!source.get("$ref").exists()) {
            return source;
        }
        Set<YamlNode> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        YamlNode target = source;
        while (target.get("$ref").exists()) {
            if (seen.size() >= MAX_LINKS || !seen.add(target)) {
                return YamlNode.missing();
            }
            target = follow(target);
        }
        return target;
    }

    public YamlNode follow(YamlNode reference) {
        return local(reference.get("$ref").text()).map(this::node).orElse(YamlNode.missing());
    }

    private Optional<String> local(String reference) {
        if (!reference.startsWith("#/") || reference.length() > MAX_POINTER || reference.contains("${")) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(URI.create(reference).getFragment());
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    private YamlNode node(String pointer) {
        if (cache.size() < MAX_CACHED) {
            return cache.computeIfAbsent(pointer, this::lookup);
        }
        return lookup(pointer);
    }

    private YamlNode lookup(String pointer) {
        YamlNode current = document;
        for (String segment : pointer.substring(1).split("/", -1)) {
            String name = segment.replace("~1", "/").replace("~0", "~");
            if (current.isList()) {
                int index = index(name);
                if (index < 0 || index >= current.items().size()) {
                    return YamlNode.missing();
                }
                current = current.items().get(index);
            } else {
                current = current.get(name);
            }
            if (!current.exists()) {
                return YamlNode.missing();
            }
        }
        return current;
    }

    private int index(String name) {
        if (name.length() > 9 || name.length() > 1 && name.startsWith("0")) {
            return -1;
        }
        try {
            return Integer.parseInt(name);
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }
}
