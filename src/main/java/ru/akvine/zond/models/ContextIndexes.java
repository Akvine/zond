package ru.akvine.zond.models;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/**
 * Производные данные живут не дольше сканирования, в том числе у проектов без Java-файлов.
 * Части проекта видят одну историю Git, но у каждой части собственные ресурсы и схема БД.
 */
public final class ContextIndexes {
    private final ConcurrentMap<Class<?>, SourceIndexes.Slot<?>> project;
    private final ConcurrentMap<Class<?>, SourceIndexes.Slot<?>> module = new ConcurrentHashMap<>();

    public ContextIndexes() {
        this(new ConcurrentHashMap<>());
    }

    private ContextIndexes(ConcurrentMap<Class<?>, SourceIndexes.Slot<?>> project) {
        this.project = project;
    }

    public ContextIndexes forModule() {
        return new ContextIndexes(project);
    }

    public <T> T project(Class<T> type, Supplier<T> build) {
        return get(project, type, build);
    }

    public <T> T module(Class<T> type, Supplier<T> build) {
        return get(module, type, build);
    }

    private <T> T get(ConcurrentMap<Class<?>, SourceIndexes.Slot<?>> indexes, Class<T> type, Supplier<T> build) {
        @SuppressWarnings("unchecked")
        SourceIndexes.Slot<T> slot = (SourceIndexes.Slot<T>) indexes.computeIfAbsent(
                type, ignored -> new SourceIndexes.Slot<T>());
        return slot.get(() -> IndexProfile.name(type), build);
    }
}
