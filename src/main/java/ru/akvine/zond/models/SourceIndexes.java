package ru.akvine.zond.models;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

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
        return slot.get(() -> IndexProfile.name(builder.getClass().getNestHost()), () -> builder.apply(sources));
    }

    /** Публикует только готовый индекс. При ошибке другой запрос сможет повторить построение. */
    public static final class Slot<T> {
        private volatile T value;
        private boolean building;

        public T get(String name, Supplier<T> builder) {
            return get(() -> name, builder);
        }

        public T get(Supplier<String> name, Supplier<T> builder) {
            T ready = value;
            if (ready != null) {
                return ready;
            }
            long start = System.nanoTime();
            synchronized (this) {
                if (value != null) {
                    IndexProfile.waited(name.get(), start);
                    return value;
                }
                if (building) {
                    throw new IllegalStateException("Циклическая зависимость индекса " + name.get());
                }
                building = true;
                try {
                    value = IndexProfile.build(name.get(), builder);
                    return value;
                } finally {
                    building = false;
                }
            }
        }
    }
}
