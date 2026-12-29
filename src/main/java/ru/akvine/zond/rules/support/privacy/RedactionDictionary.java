package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.models.ScanContext;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

/**
 * Локальный индекс фрагментов, которые другое правило может вставить без названия поля.
 * Общий для модулей одного сканирования. Сами значения в индексе не сохраняются.
 * Префикс и длина отбрасывают неподходящие позиции. Перед скрытием проверяется отпечаток всей строки.
 */
public final class RedactionDictionary {
    private static final int PREFIX_LENGTH = 3;
    private static final int MAX_CHARS = 2_000_000;
    private static final int MAX_VALUES = 32_768;
    private static final int MAX_VALUE = 65_536;
    private static final String OMITTED = "Текст скрыт из-за большого числа чувствительных значений в проекте.";

    private final Map<Integer, Integer> longest = new HashMap<>();
    private final Set<Long> candidates = new HashSet<>();
    private final Set<String> fingerprints = new HashSet<>();
    private final BitSet initial = new BitSet();
    private final MessageDigest digest = digest();
    private int chars;
    private boolean exceeded;

    public static RedactionDictionary of(ScanContext context) {
        return context.indexes().project(RedactionDictionary.class, RedactionDictionary::new);
    }

    public static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Нет поддержки SHA-256 в JDK", exception);
        }
    }

    public void credential(String input) {
        String text = CredentialValues.unquote(input.strip());
        for (int i = 0; i < 12; i++) {
            int split = CredentialValues.separator(text);
            if (split < 0) {
                break;
            }
            text = CredentialValues.unquote(text.substring(split + 1, text.length() - 1).strip());
        }
        remember(text);
        int space = text.indexOf(' ');
        if (space > 0 && (text.regionMatches(true, 0, "Bearer ", 0, 7)
                || text.regionMatches(true, 0, "Basic ", 0, 6))) {
            remember(text.substring(space + 1));
        }
    }

    public synchronized void remember(String value) {
        if (exceeded || value == null || value.length() < PREFIX_LENGTH || value.isBlank()) {
            return;
        }
        if (value.length() > MAX_VALUE) {
            exceedLimit();
            return;
        }
        if (!fingerprints.add(fingerprint(value))) {
            return;
        }
        if (chars + value.length() > MAX_CHARS || fingerprints.size() > MAX_VALUES) {
            exceedLimit();
            return;
        }
        chars += value.length();
        initial.set(value.charAt(0));
        longest.merge(prefix(value, 0), value.length(), Math::max);
        candidates.add(candidate(value.length(), value.hashCode()));
    }

    public synchronized void exceedLimit() {
        exceeded = true;
        longest.clear();
        candidates.clear();
        fingerprints.clear();
        initial.clear();
    }

    public synchronized String fingerprint(String value) {
        return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    public static long candidate(int length, int hash) {
        return ((long) length << Integer.SIZE) | Integer.toUnsignedLong(hash);
    }

    public static int prefix(String text, int start) {
        int result = 0;
        for (int i = 0; i < PREFIX_LENGTH; i++) {
            result = 31 * result + text.charAt(start + i);
        }
        return result;
    }

    public synchronized String mask(String raw) {
        if (raw.isEmpty()) {
            return raw;
        }
        if (exceeded) {
            return OMITTED;
        }
        PrivateText masked = new PrivateText(raw).scan();
        if (longest.isEmpty()) {
            return masked.result();
        }
        long remaining = 16_384L + raw.length() * 128L;
        for (int start = 0; start + PREFIX_LENGTH <= raw.length(); start++) {
            if (!initial.get(raw.charAt(start))) {
                continue;
            }
            int hash = prefix(raw, start);
            Integer length = longest.get(hash);
            if (length == null) {
                continue;
            }
            int last = Math.min(raw.length() - start, length);
            remaining -= last;
            if (remaining < 0) {
                return OMITTED;
            }
            for (int size = PREFIX_LENGTH; size <= last; size++) {
                if (size > PREFIX_LENGTH) {
                    hash = 31 * hash + raw.charAt(start + size - 1);
                }
                if (!candidates.contains(candidate(size, hash))) {
                    continue;
                }
                int end = start + size;
                if (size == PREFIX_LENGTH && !bounded(raw, start, end)) {
                    continue;
                }
                if (fingerprints.contains(fingerprint(raw.substring(start, end)))) {
                    masked.hide(start, end);
                }
            }
        }
        return masked.result();
    }

    public static boolean bounded(String text, int start, int end) {
        return (start == 0 || !Character.isLetterOrDigit(text.charAt(start - 1)))
                && (end == text.length() || !Character.isLetterOrDigit(text.charAt(end)));
    }
}
