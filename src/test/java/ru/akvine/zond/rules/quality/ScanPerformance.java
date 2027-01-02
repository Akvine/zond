package ru.akvine.zond.rules.quality;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.ToLongFunction;

/** Отдельная JVM задачи accuracyGate. Нагрузка включает загрузку исходников и правила, без компиляции фикстур. */
public record ScanPerformance(long wallNanos, long cpuNanos, long allocatedBytes, long peakHeapBytes) {
    private static final long MIB = 1024L * 1024;
    private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();

    public ScanPerformance {
        if (wallNanos <= 0 || cpuNanos <= 0 || allocatedBytes <= 0 || peakHeapBytes <= 0) {
            throw new IllegalArgumentException("Для сравнения необходимы корректные замеры времени и памяти");
        }
    }

    public static String environment() {
        return String.join("/", System.getProperty("os.name"), System.getProperty("os.arch"),
                System.getProperty("java.runtime.version"), Long.toString(Runtime.getRuntime().maxMemory()),
                Integer.toString(Runtime.getRuntime().availableProcessors()),
                String.join("+", ManagementFactory.getGarbageCollectorMXBeans().stream()
                        .map(java.lang.management.MemoryManagerMXBean::getName).sorted().toList()));
    }

    public static final class Peak implements AutoCloseable {
        private volatile boolean running = true;
        private long bytes;
        private final Thread sampler;

        public Peak() {
            sampler = Thread.ofPlatform().name("zond-quality-sampler").daemon().start(this::monitor);
        }

        public void monitor() {
            while (running) {
                bytes = Math.max(bytes, MEMORY.getHeapMemoryUsage().getUsed());
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
            }
        }

        @Override
        public void close() throws InterruptedException {
            running = false;
            LockSupport.unpark(sampler);
            sampler.join();
        }

        public long used() {
            return Math.max(bytes, MEMORY.getHeapMemoryUsage().getUsed());
        }
    }

    public static ScanPerformance measure(AccuracyRunner runner, Map<String, Boolean> expected)
            throws InterruptedException {
        if (!(ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean threads)
                || !threads.isThreadAllocatedMemorySupported() || !threads.isThreadAllocatedMemoryEnabled()
                || !(ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os)) {
            throw new IllegalStateException("Для замеров требуется поддержка MXBean JVM");
        }
        // Только в изолированном измерительном процессе. Время подготовки не включаем в результат.
        System.gc();
        Peak peak = new Peak();
        long bytes = threads.getTotalThreadAllocatedBytes();
        long cpu = os.getProcessCpuTime();
        long wall = System.nanoTime();
        Map<String, Boolean> detected;
        try (peak) {
            detected = runner.run();
        }
        long elapsed = System.nanoTime() - wall;
        long cost = os.getProcessCpuTime() - cpu;
        long allocated = threads.getTotalThreadAllocatedBytes() - bytes;
        if (!expected.equals(detected)) {
            throw new IllegalStateException("Набор находок меняется при повторном прогоне");
        }
        return new ScanPerformance(elapsed, cost, allocated, peak.used());
    }

    public static long median(List<ScanPerformance> samples, ToLongFunction<ScanPerformance> measure) {
        if (samples.isEmpty() || samples.size() % 2 == 0) {
            throw new IllegalArgumentException("Ожидается нечётное число измерений");
        }
        return samples.stream().mapToLong(measure).sorted().skip(samples.size() / 2).findFirst().orElseThrow();
    }

    public static ScanPerformance median(List<ScanPerformance> samples) {
        return new ScanPerformance(median(samples, ScanPerformance::wallNanos), median(samples, ScanPerformance::cpuNanos),
                median(samples, ScanPerformance::allocatedBytes), median(samples, ScanPerformance::peakHeapBytes));
    }

    public List<String> regressions(ScanPerformance base) {
        List<String> errors = new ArrayList<>();
        check(errors, "wall", wallNanos, base.wallNanos, 0.30, TimeUnit.MILLISECONDS.toNanos(120));
        check(errors, "cpu", cpuNanos, base.cpuNanos, 0.20, TimeUnit.MILLISECONDS.toNanos(100));
        check(errors, "allocated", allocatedBytes, base.allocatedBytes, 0.12, 8 * MIB);
        check(errors, "heap", peakHeapBytes, base.peakHeapBytes, 0.20, 32 * MIB);
        return errors;
    }

    public static void check(List<String> errors, String label, long now, long base, double fraction, long noise) {
        if (now - base > Math.max(noise, base * fraction)) {
            errors.add(label + " · " + base + " → " + now);
        }
    }
}
