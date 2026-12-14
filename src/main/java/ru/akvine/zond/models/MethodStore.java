package ru.akvine.zond.models;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;
import java.util.stream.Stream;

/** Между запусками хранятся хеши и целочисленные сводки. Ни AST, ни Java-сериализации. */
public final class MethodStore {
    private static final String VERSION = "zond-4";
    private final Map<String, Integer> previous = new HashMap<>();
    private final Map<String, Integer> current = new ConcurrentHashMap<>();
    private final Map<String, String> previousProofs = new HashMap<>();
    private final Map<String, String> proofs = new ConcurrentHashMap<>();
    private final Path file;
    private final int limit;
    private final java.util.concurrent.atomic.LongAdder reused = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder cleanFiles = new java.util.concurrent.atomic.LongAdder();
    private boolean failed;

    public MethodStore(Path root, Path directory, int memoryMb) {
        file = directory == null
                ? null
                : directory.resolve(hash(root.toAbsolutePath().normalize().toString()) + ".zcache");
        limit = memoryMb > 0 ? (int) Math.min(100_000L, memoryMb * 512L) : 50_000;
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            if (Files.size(file) > 16_000_000) {
                return;
            }
            try (Stream<String> lines = Files.lines(file)) {
                lines.limit(limit).forEach(line -> {
                    String[] fields = line.split(" ");
                    if (fields.length == 3
                            && fields[0].matches("[a-f0-9]{64}")
                            && fields[2].equals(hash(fields[0] + " " + fields[1]))) {
                        if (fields[1].startsWith("P") && fields[1].length() < 1024) {
                            previousProofs.put(fields[0], fields[1].substring(1));
                        } else {
                            previous.put(fields[0], Integer.valueOf(fields[1]));
                        }
                    }
                });
            }
        } catch (IOException | RuntimeException unreadable) {
            previous.clear();
            previousProofs.clear();
            failed = true;
        }
    }

    public static String hash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest((VERSION + "\n" + value).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public boolean enabled() {
        return file != null;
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
        if (current.size() < limit) {
            current.put(key, 0);
        }
    }

    public boolean failed() {
        return failed;
    }

    public String proof(String key) {
        return previousProofs.get(key);
    }

    public void rememberProof(String key, String result) {
        if (proofs.size() < Math.min(4096, limit / 4)) {
            proofs.put(key, result);
        }
    }

    public int get(String key, IntSupplier calculate) {
        Integer cached = previous.get(key);
        if (cached != null) {
            reused.increment();
        }
        int result = cached == null ? calculate.getAsInt() : cached;
        if (current.size() < limit) {
            current.put(key, result);
        }
        return result;
    }

    public void save() {
        if (file == null || current.isEmpty() && proofs.isEmpty()) {
            return;
        }
        Path tmp = null;
        try {
            Files.createDirectories(file.getParent());
            tmp = Files.createTempFile(file.getParent(), "analysis-", ".tmp");
            try (BufferedWriter out = Files.newBufferedWriter(tmp)) {
                for (String key : new TreeSet<>(proofs.keySet())) {
                    String payload = key + " P" + proofs.get(key);
                    out.write(payload + " " + hash(payload));
                    out.newLine();
                }
                int remaining = limit - proofs.size();
                for (String key : new TreeSet<>(current.keySet())) {
                    if (remaining-- <= 0) {
                        break;
                    }
                    String payload = key + " " + current.get(key);
                    out.write(payload + " " + hash(payload));
                    out.newLine();
                }
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | SecurityException cannotSave) {
            failed = true;
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }
}
