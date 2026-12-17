package ru.akvine.zond.models;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Файл zond-4. Каждая строка содержит ключ, число или доказательство с префиксом P и контрольную сумму. */
public final class MethodCacheFile {
    private static final byte[] PREFIX = "zond-4\n".getBytes(StandardCharsets.UTF_8);
    private static final HexFormat HEX = HexFormat.of();
    private static final int HASH_LENGTH = 64;
    private static final int VALUE_START = HASH_LENGTH + 1;
    private static final int MAX_PROOF_LENGTH = 1022;
    private static final int MAX_BYTES = 16_000_000;
    // Символ Java занимает до трёх байт UTF-8. Ещё три байта нужны для пробелов и префикса P.
    private static final int MAX_LINE = 2 * HASH_LENGTH + 3 + MAX_PROOF_LENGTH * 3;
    private final Path file;

    public MethodCacheFile(Path root, Path directory) {
        file = directory.resolve(hash(root.toAbsolutePath().normalize().toString()) + ".zcache");
    }

    public static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static String hash(String value) {
        MessageDigest digest = newDigest();
        digest.update(PREFIX);
        return HEX.formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    public static boolean supportsProof(String proof) {
        return proof != null && proof.length() <= MAX_PROOF_LENGTH && proof.indexOf(' ') < 0
                && proof.indexOf('\n') < 0 && proof.indexOf('\r') < 0;
    }

    public void read(Map<String, Integer> summaries, Map<String, String> proofs, int limit, int proofLimit)
            throws IOException {
        if (limit <= 0 || !Files.isRegularFile(file) || Files.size(file) > MAX_BYTES) {
            return;
        }
        MessageDigest digest = newDigest();
        byte[] buffer = new byte[8192];
        // Лишний байт помечает слишком длинную строку. Повреждённая запись не расширяет буфер.
        byte[] line = new byte[MAX_LINE + 1];
        int length = 0;
        int remaining = MAX_BYTES;
        try (InputStream input = Files.newInputStream(file)) {
            while (remaining > 0) {
                int count = input.read(buffer, 0, Math.min(buffer.length, remaining));
                if (count < 0) {
                    break;
                }
                remaining -= count;
                for (int index = 0; index < count; index++) {
                    byte value = buffer[index];
                    if (value == '\n' || value == '\r') {
                        if (length > 0) {
                            decode(line, length, digest, summaries, proofs, proofLimit);
                            length = 0;
                            if (--limit == 0) {
                                return;
                            }
                        }
                    } else if (length < line.length) {
                        line[length++] = value;
                    }
                }
            }
        }
        if (length > 0) {
            decode(line, length, digest, summaries, proofs, proofLimit);
        }
    }

    public static void decode(byte[] line, int length, MessageDigest digest, Map<String, Integer> summaries,
                              Map<String, String> proofs, int proofLimit) {
        int end = length - HASH_LENGTH - 1;
        if (length > MAX_LINE || end <= VALUE_START || line[HASH_LENGTH] != ' ' || line[end] != ' ') {
            return;
        }
        for (int index = 0; index < HASH_LENGTH; index++) {
            byte digit = line[index];
            if (!(digit >= '0' && digit <= '9' || digit >= 'a' && digit <= 'f')) {
                return;
            }
        }
        if (!checksumMatches(digest, line, end)) {
            return;
        }
        String key = new String(line, 0, HASH_LENGTH, StandardCharsets.US_ASCII);
        if (line[VALUE_START] == 'P') {
            if (proofs.size() < proofLimit) {
                String proof = new String(line, VALUE_START + 1, end - VALUE_START - 1, StandardCharsets.UTF_8);
                if (supportsProof(proof)) {
                    proofs.put(key, proof);
                }
            }
            return;
        }
        try {
            String value = new String(line, VALUE_START, end - VALUE_START, StandardCharsets.US_ASCII);
            summaries.put(key, Integer.valueOf(value));
        } catch (NumberFormatException invalidEntry) {
            // Ошибка одной сводки не отменяет проверенные записи в том же файле.
        }
    }

    public static boolean checksumMatches(MessageDigest digest, byte[] line, int end) {
        digest.update(PREFIX);
        digest.update(line, 0, end);
        int start = end + 1;
        for (byte value : digest.digest()) {
            if (HEX.toHighHexDigit(value) != line[start] || HEX.toLowHexDigit(value) != line[start + 1]) {
                return false;
            }
            start += 2;
        }
        return true;
    }

    public void save(Map<String, Integer> summaries, Map<String, String> proofs, int limit) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), "analysis-", ".tmp");
        try {
            try (OutputStream output = new BufferedOutputStream(Files.newOutputStream(temporary))) {
                Writer writer = new Writer(output, limit, MAX_BYTES);
                writer.writeEntries(proofs, "P");
                writer.writeEntries(summaries, "");
            }
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Оба вида записей делят общий бюджет. Сначала сохраняем более дорогие результаты SMT. */
    public static final class Writer {
        private final OutputStream output;
        private final MessageDigest digest = newDigest();
        private final byte[] suffix = new byte[HASH_LENGTH + 2];
        private int entriesLeft;
        private int bytesLeft;

        public Writer(OutputStream output, int entriesLeft, int bytesLeft) {
            this.output = output;
            this.entriesLeft = entriesLeft;
            this.bytesLeft = bytesLeft;
            suffix[0] = ' ';
            suffix[suffix.length - 1] = '\n';
        }

        public void writeEntries(Map<String, ?> entries, String prefix) throws IOException {
            List<String> keys = new ArrayList<>(entries.keySet());
            keys.sort(null);
            for (String key : keys) {
                if (entriesLeft <= 0) {
                    return;
                }
                byte[] payload = (key + " " + prefix + entries.get(key)).getBytes(StandardCharsets.UTF_8);
                int bytes = payload.length + suffix.length;
                if (bytes > bytesLeft) {
                    return;
                }
                digest.update(PREFIX);
                int offset = 1;
                for (byte value : digest.digest(payload)) {
                    suffix[offset++] = (byte) HEX.toHighHexDigit(value);
                    suffix[offset++] = (byte) HEX.toLowHexDigit(value);
                }
                output.write(payload);
                output.write(suffix);
                bytesLeft -= bytes;
                entriesLeft--;
            }
        }
    }
}
