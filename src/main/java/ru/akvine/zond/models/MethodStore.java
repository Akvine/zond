package ru.akvine.zond.models;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntSupplier;

/** Между запусками хранятся хеши и целочисленные сводки. Ни AST, ни Java-сериализации. */
public final class MethodStore {
    private static final int DEFAULT_LIMIT = 50_000;
    private static final int MAX_ENTRIES = 100_000;
    private static final int ENTRIES_PER_MB = 512;
    private static final int MAX_PROOFS = 4096;

    // Предыдущие результаты после загрузки только читаются, в том числе из параллельных правил.
    private final Map<String, Integer> previous = new HashMap<>();
    private final Map<String, String> previousProofs = new HashMap<>();
    private final Map<String, Integer> current = new HashMap<>();
    private final Map<String, String> proofs = new HashMap<>();
    private final MethodCacheFile cache;
    private final int limit;
    private final int proofLimit;
    private final LongAdder reused = new LongAdder();
    private final LongAdder cleanFiles = new LongAdder();
    private volatile boolean failed;

    public MethodStore(Path root, Path directory, int memoryMb) {
        cache = directory == null ? null : new MethodCacheFile(root, directory);
        limit = memoryMb > 0 ? (int) Math.min(MAX_ENTRIES, (long) memoryMb * ENTRIES_PER_MB) : DEFAULT_LIMIT;
        proofLimit = Math.min(MAX_PROOFS, limit / 4);
        if (cache == null) {
            return;
        }
        try {
            cache.read(previous, previousProofs, limit, proofLimit);
        } catch (IOException | SecurityException unreadable) {
            previous.clear();
            previousProofs.clear();
            failed = true;
        }
    }

    public static String hash(String value) {
        return MethodCacheFile.hash(value);
    }

    public boolean enabled() {
        return cache != null;
    }

    public long hits() {
        return reused.sum();
    }

    public long syntaxHits() {
        return cleanFiles.sum();
    }

    public boolean previouslyClean(String key) {
        if (!Integer.valueOf(0).equals(previous.get(key))) {
            return false;
        }
        cleanFiles.increment();
        rememberClean(key);
        return true;
    }

    public void rememberClean(String key) {
        rememberSummary(key, 0);
    }

    public boolean failed() {
        return failed;
    }

    public String proof(String key) {
        return previousProofs.get(key);
    }

    // Проверка лимита и добавление неделимы. Сам расчёт правила не удерживает монитор.
    public synchronized void rememberProof(String key, String result) {
        if (enabled() && proofs.size() < proofLimit && MethodCacheFile.supportsProof(result)) {
            proofs.put(key, result);
        }
    }

    public synchronized void rememberSummary(String key, int result) {
        if (enabled() && current.size() < limit) {
            current.put(key, result);
        }
    }

    public int get(String key, IntSupplier calculate) {
        Integer cached = previous.get(key);
        if (cached != null) {
            reused.increment();
        }
        int result = cached == null ? calculate.getAsInt() : cached;
        rememberSummary(key, result);
        return result;
    }

    public synchronized void save() {
        if (cache == null || current.isEmpty() && proofs.isEmpty()) {
            return;
        }
        try {
            cache.save(current, proofs, limit);
        } catch (IOException | SecurityException cannotSave) {
            failed = true;
        }
    }
}
