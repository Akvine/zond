package ru.akvine.zond.models;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/**
 * Производные данные живут не дольше сканирования, в том числе у проектов без Java-файлов.
 * Части проекта видят одну историю Git, но у каждой части собственные ресурсы и схема БД.
 */
public final class ContextIndexes {
    private final ConcurrentMap<Class<?>, Object> project;
    private final ConcurrentMap<Class<?>, Object> module = new ConcurrentHashMap<>();

    public ContextIndexes() {
        this(new ConcurrentHashMap<>());
    }

    private ContextIndexes(ConcurrentMap<Class<?>, Object> project) {
        this.project = project;
    }

    public ContextIndexes forModule() {
        return new ContextIndexes(project);
    }

    public <T> T project(Class<T> type, Supplier<T> build) {
        return type.cast(project.computeIfAbsent(type, ignored -> build.get()));
    }

    public <T> T module(Class<T> type, Supplier<T> build) {
        return type.cast(module.computeIfAbsent(type, ignored -> build.get()));
    }
}
