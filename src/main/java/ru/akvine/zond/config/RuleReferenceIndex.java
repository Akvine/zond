package ru.akvine.zond.config;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Поиск в обе стороны между правилами и ключами настроек. У значения сохраняется приоритет
 * первого объявления, даже когда одно правило задано кодом, текущим и прежним именем одновременно.
 */
public final class RuleReferenceIndex<T> {
    private final Map<String, Entry<T>> codes = new HashMap<>();
    private final Map<String, Entry<T>> names = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private int nextPosition;

    public record Entry<T>(int position, T value) {
    }

    public void addRule(String code, String name, T rule) {
        Entry<T> entry = new Entry<>(nextPosition++, rule);
        codes.putIfAbsent(normalizeCode(code), entry);
        names.putIfAbsent(name, entry);
        names.putIfAbsent(RuleSettings.OLD_NAME_PREFIX + name, entry);
    }

    public void addSetting(String selector, T value) {
        Entry<T> entry = new Entry<>(nextPosition++, value);
        codes.putIfAbsent(normalizeCode(selector), entry);
        String name = selector.trim();
        names.putIfAbsent(name, entry);
        // У некоторых действующих правил имя само начинается с Check, сохраняем оба варианта.
        String prefix = RuleSettings.OLD_NAME_PREFIX;
        if (name.regionMatches(true, 0, prefix, 0, prefix.length())) {
            names.putIfAbsent(name.substring(prefix.length()), entry);
        }
    }

    public Optional<T> ruleFor(String selector) {
        return lookup(selector, selector.trim());
    }

    public Optional<T> settingFor(String code, String name) {
        return lookup(code, name);
    }

    private Optional<T> lookup(String code, String name) {
        Entry<T> byCode = codes.get(normalizeCode(code));
        Entry<T> byName = names.get(name);
        if (byCode != null && (byName == null || byCode.position() < byName.position())) {
            return Optional.of(byCode.value());
        }
        return Optional.ofNullable(byName).map(Entry::value);
    }

    // jr:193, jr-193, JR_193 -> jr193
    public static String normalizeCode(String code) {
        return code.toLowerCase(Locale.ROOT).replace(":", "").replace("-", "").replace("_", "");
    }
}
