package ru.akvine.zond.rules.support;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.SourceIndexes;

/** Правила разделяют индекс только внутри одного запуска и одного модуля. */
public final class PerSources<T> {
    private final SourceIndexes.Key<T> key = new SourceIndexes.Key<>();
    private final List<Entry<T>> standalone = new ArrayList<>();

    public T get(List<SourceFile> sources, Function<List<SourceFile>, T> builder) {
        if (sources.isEmpty()) {
            return builder.apply(sources);
        }
        Optional<AnalysisRun> run = AnalysisRun.of(sources.getFirst().unit());
        if (run.isPresent()) {
            return run.get().indexes().get(key, sources, builder);
        }
        return standaloneIndex(sources, builder);
    }

    // При прямом вызове правила без Scanner нет владельца с известным сроком жизни.
    // Сам индекс тоже может ссылаться на исходники, поэтому обе ссылки слабые.
    public synchronized T standaloneIndex(List<SourceFile> sources, Function<List<SourceFile>, T> builder) {
        standalone.removeIf(
                entry -> entry.sources().refersTo(null) || entry.value().refersTo(null));
        for (Entry<T> entry : standalone) {
            if (entry.sources().refersTo(sources)) {
                T value = entry.value().get();
                if (value != null) {
                    return value;
                }
            }
        }
        T value = builder.apply(sources);
        standalone.add(new Entry<>(new WeakReference<>(sources), new WeakReference<>(value)));
        return value;
    }

    private record Entry<T>(WeakReference<List<SourceFile>> sources, WeakReference<T> value) {}
}
