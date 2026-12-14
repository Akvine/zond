package ru.akvine.zond.models;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Индексы одного запуска. Два модуля могут содержать одинаковые файлы, но иметь разные связи.
 * Поэтому ключом служит экземпляр списка исходников, который разделяют правила модуля.
 */
public final class SourceIndexes {
    public static final class Key<T> {
    }

    private final Map<List<SourceFile>, Map<Key<?>, Slot<?>>> modules = new IdentityHashMap<>();

    public <T> T get(Key<T> key, List<SourceFile> sources, Function<List<SourceFile>, T> builder) {
        Slot<T> slot;
        synchronized (modules) {
            Map<Key<?>, Slot<?>> indexes = modules.computeIfAbsent(sources, ignored -> new IdentityHashMap<>());
            // Один и тот же экземпляр Key<T> всегда соответствует значению типа T.
            @SuppressWarnings("unchecked")
            Slot<T> cached = (Slot<T>) indexes.computeIfAbsent(key, ignored -> new Slot<T>());
            slot = cached;
        }
        // Построение графа может запросить другие индексы. Общий монитор в этот момент уже свободен.
        synchronized (slot) {
            if (slot.value == null) {
                slot.value = builder.apply(sources);
            }
            return slot.value;
        }
    }

    public static final class Slot<T> {
        private T value;
    }
}
