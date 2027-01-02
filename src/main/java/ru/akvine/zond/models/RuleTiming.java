package ru.akvine.zond.models;

import java.util.List;

/** Полная длительность правила с отдельной разбивкой на свою работу, общие индексы и ожидание. */
public record RuleTiming(String code, String name, long nanos, long allocatedBytes, List<IndexProfile.Timing> indexes) {
    public RuleTiming {
        indexes = List.copyOf(indexes);
    }

    public RuleTiming(String code, String name, long nanos, long allocatedBytes) {
        this(code, name, nanos, allocatedBytes, List.of());
    }

    public RuleTiming(String code, String name, long nanos) {
        this(code, name, nanos, -1L);
    }

    public static RuleTiming sum(RuleTiming before, RuleTiming after) {
        long bytes = before.allocatedBytes() < 0 || after.allocatedBytes() < 0
                ? -1 : before.allocatedBytes() + after.allocatedBytes();
        return new RuleTiming(after.code(), after.name(), before.nanos() + after.nanos(), bytes,
                java.util.stream.Stream.concat(before.indexes().stream(), after.indexes().stream()).toList());
    }

    public long indexNanos() {
        return indexes.stream().mapToLong(IndexProfile.Timing::nanos).sum();
    }

    public long waitingNanos() {
        return indexes.stream().mapToLong(IndexProfile.Timing::waitingNanos).sum();
    }

    public long ownNanos() {
        return Math.max(0, nanos - indexNanos() - waitingNanos());
    }

    public long ownBytes() {
        return allocatedBytes < 0 ? -1
                : Math.max(0, allocatedBytes - indexes.stream().mapToLong(index -> Math.max(0, index.allocatedBytes())).sum());
    }
}
