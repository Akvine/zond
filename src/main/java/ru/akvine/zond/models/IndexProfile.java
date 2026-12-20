package ru.akvine.zond.models;

import com.sun.management.ThreadMXBean;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;

/** Собственное время вложенных построителей индексов в пределах одного запуска правила. */
public final class IndexProfile implements AutoCloseable {
    private static final ThreadLocal<IndexProfile> CURRENT = new ThreadLocal<>();

    public record Timing(String name, int builds, long nanos, long waitingNanos, long allocatedBytes) {}

    public static final class Counter {
        private int builds;
        private long nanos;
        private long waiting;
        private long allocated;

        public Counter() {
        }
    }

    private final IndexProfile parent;
    private final ThreadMXBean memory;
    private final Map<String, Counter> counters = new TreeMap<>();
    private long accounted;
    private long allocations;

    public IndexProfile(ThreadMXBean memory) {
        this.parent = CURRENT.get();
        this.memory = memory;
        CURRENT.set(this);
    }

    public static <T> T build(String name, Supplier<T> builder) {
        IndexProfile active = CURRENT.get();
        return active == null ? builder.get() : active.measure(name, builder);
    }

    public static void waited(String name, long since) {
        IndexProfile active = CURRENT.get();
        if (active != null) {
            long elapsed = System.nanoTime() - since;
            active.accounted += elapsed;
            active.counters.computeIfAbsent(name, ignored -> new Counter()).waiting += elapsed;
        }
    }

    public static String name(Class<?> type) {
        Class<?> owner = type.getEnclosingClass();
        return owner == null ? type.getSimpleName() : owner.getSimpleName() + "." + type.getSimpleName();
    }

    private <T> T measure(String name, Supplier<T> builder) {
        long before = accounted;
        long beforeBytes = allocations;
        long memoryStart = allocated();
        long start = System.nanoTime();
        try {
            return builder.get();
        } finally {
            long exclusive = Math.max(0, System.nanoTime() - start - (accounted - before));
            long exclusiveBytes = Math.max(0, allocated() - memoryStart - (allocations - beforeBytes));
            Counter counter = counters.computeIfAbsent(name, ignored -> new Counter());
            counter.builds++;
            counter.nanos += exclusive;
            counter.allocated += exclusiveBytes;
            accounted += exclusive;
            allocations += exclusiveBytes;
        }
    }

    private long allocated() {
        return memory == null ? 0 : memory.getCurrentThreadAllocatedBytes();
    }

    public List<Timing> snapshot() {
        List<Timing> result = new ArrayList<>(counters.size());
        counters.forEach((name, value) -> result.add(new Timing(name, value.builds, value.nanos, value.waiting,
                memory == null ? -1 : value.allocated)));
        return List.copyOf(result);
    }

    @Override
    public void close() {
        if (parent == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(parent);
        }
    }
}
