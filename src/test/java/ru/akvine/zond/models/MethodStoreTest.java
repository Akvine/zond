package ru.akvine.zond.models;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

public class MethodStoreTest {
    @TempDir
    public Path root;

    @Test
    public void reusesLegacySummariesAndProofsWithWindowsOrUnixLineEndings() throws Exception {
        String clean = legacyHash("каталог/Пример.java");
        String method = legacyHash("integer");
        String proof = legacyHash("SMT");
        assertThat(MethodStore.hash("каталог/Пример.java")).isEqualTo(clean);
        Files.writeString(file(), entry(clean, "0") + "\r\n" + entry(method, "-2147483648") + "\n"
                + entry(proof, "PA,true,-1"));

        MethodStore store = new MethodStore(root, root, 0);
        AtomicInteger calculated = new AtomicInteger();
        assertThat(store.previouslyClean(clean)).isTrue();
        assertThat(store.get(method, calculated::incrementAndGet)).isEqualTo(Integer.MIN_VALUE);
        assertThat(store.proof(proof)).isEqualTo("A,true,-1");
        assertThat(calculated).hasValue(0);
        assertThat(store.syntaxHits()).isOne();
        assertThat(store.hits()).isOne();
        store.rememberProof(proof, store.proof(proof));
        store.save();

        List<String> lines = Files.readAllLines(file());
        assertThat(lines).hasSize(3);
        assertThat(lines.getFirst()).isEqualTo(entry(proof, "PA,true,-1"));
        assertThat(lines.subList(1, 3)).containsExactlyInAnyOrder(entry(clean, "0"), entry(method, "-2147483648"))
                .isSorted();
        assertThat(store.failed()).isFalse();
    }

    @Test
    public void skipsCorruptOrOversizedEntriesWithoutDiscardingValidNeighbours() throws Exception {
        String first = legacyHash("first");
        String last = legacyHash("last");
        String invalid = legacyHash("invalid");
        Files.writeString(file(), String.join("\n",
                entry(first, "123"),
                " ".repeat(100_000),
                entry(invalid, "P" + "x".repeat(1023)),
                entry(invalid, "2147483648"),
                invalid + " 0 " + "0".repeat(64),
                entry(invalid.toUpperCase(java.util.Locale.ROOT), "0"),
                entry(last, "0")));

        MethodStore store = new MethodStore(root, root, 0);
        assertThat(store.get(first, () -> 0)).isEqualTo(123);
        assertThat(store.previouslyClean(last)).isTrue();
        assertThat(store.proof(invalid)).isNull();
        assertThat(store.get(invalid, () -> 42)).isEqualTo(42);
        assertThat(store.failed()).isFalse();
    }

    @Test
    public void rejectsOversizedInputBeforeUsingItsFirstEntry() throws Exception {
        String known = legacyHash("known");
        Files.writeString(file(), entry(known, "0") + "\n");
        try (FileChannel data = FileChannel.open(file(), StandardOpenOption.WRITE)) {
            data.position(16_000_000L);
            data.write(ByteBuffer.wrap(new byte[] {0}));
        }
        MethodStore store = new MethodStore(root, root, 0);
        assertThat(store.previouslyClean(known)).isFalse();
    }

    @Test
    public void byteBudgetCountsUtf8AndKeepsOnlyWholeRecords() throws Exception {
        String key = legacyHash("proof");
        String proof = "A,значение";
        byte[] expected = (entry(key, "P" + proof) + "\n").getBytes(StandardCharsets.UTF_8);

        ByteArrayOutputStream full = new ByteArrayOutputStream();
        MethodCacheFile.Writer writer = new MethodCacheFile.Writer(full, 2, expected.length);
        writer.writeEntries(Map.of(key, proof), "P");
        writer.writeEntries(Map.of(legacyHash("ignored"), 1), "");
        assertThat(full.toByteArray()).isEqualTo(expected);

        ByteArrayOutputStream small = new ByteArrayOutputStream();
        new MethodCacheFile.Writer(small, 2, expected.length - 1).writeEntries(Map.of(key, proof), "P");
        assertThat(small.size()).isZero();
    }

    @Test
    public void ignoresOversizedOrMultilineProofsOnWrite() throws Exception {
        MethodStore store = new MethodStore(root, root, 1);
        String proof = "a".repeat(1022);
        String key = legacyHash("valid");
        store.rememberProof(legacyHash("too-long"), proof + "a");
        store.rememberProof(legacyHash("two-lines"), "A\nN");
        store.rememberProof(key, proof);
        store.save();
        assertThat(Files.readAllLines(file())).containsExactly(entry(key, "P" + proof));
        assertThat(new MethodStore(root, root, 1).proof(key)).isEqualTo(proof);
    }

    @Test
    public void parallelWritersShareOneEntryBudgetAndProofQuota() throws Exception {
        MethodStore store = new MethodStore(root, root, 1);
        List<Future<?>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(6)) {
            for (int task = 0; task < 6; task++) {
                String prefix = task + "/";
                results.add(pool.submit(() -> {
                    for (int index = 0; index < 200; index++) {
                        store.rememberClean(MethodStore.hash(prefix + "source/" + index));
                        store.rememberProof(MethodStore.hash(prefix + "proof/" + index), "A");
                    }
                }));
            }
            for (Future<?> result : results) {
                result.get();
            }
        }
        store.save();
        List<String> lines = Files.readAllLines(file());
        assertThat(lines).hasSize(512).doesNotHaveDuplicates();
        assertThat(lines.stream().filter(line -> line.contains(" PA "))).hasSize(128);
        MethodStore reloaded = new MethodStore(root, root, 1);
        assertThat(reloaded.proof(lines.getFirst().substring(0, 64))).isEqualTo("A");
        assertThat(reloaded.previouslyClean(lines.getLast().substring(0, 64))).isTrue();
    }

    @Test
    public void fallsBackToComputationWhenDisabledOrStorageIsUnavailable() throws IOException {
        MethodStore disabled = new MethodStore(root, null, 0);
        String key = MethodStore.hash("key");
        assertThat(disabled.enabled()).isFalse();
        assertThat(disabled.get(key, () -> 12)).isEqualTo(12);
        disabled.save();
        assertThat(disabled.failed()).isFalse();
        assertThat(root).isEmptyDirectory();

        Path occupied = Files.writeString(root.resolve("file"), "original");
        MethodStore unavailable = new MethodStore(root, occupied, 0);
        assertThat(unavailable.get(key, () -> -1)).isEqualTo(-1);
        unavailable.save();
        assertThat(unavailable.failed()).isTrue();
        assertThat(Files.readString(occupied)).isEqualTo("original");
    }

    public Path file() throws NoSuchAlgorithmException {
        return root.resolve(legacyHash(root.toAbsolutePath().normalize().toString()) + ".zcache");
    }

    public String entry(String key, String value) throws NoSuchAlgorithmException {
        String payload = key + " " + value;
        return payload + " " + legacyHash(payload);
    }

    // Отдельная реализация формата zond-4 фиксирует совместимость с уже записанными кешами.
    public String legacyHash(String value) throws NoSuchAlgorithmException {
        byte[] bytes = ("zond-4\n" + value).getBytes(StandardCharsets.UTF_8);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
