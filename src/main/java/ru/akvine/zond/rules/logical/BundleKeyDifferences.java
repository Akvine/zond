package ru.akvine.zond.rules.logical;

import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.TextFiles;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Показывает отличающийся символ, если ключи не совпали в обе стороны. */
public final class BundleKeyDifferences {
    private static final int MAX_PAIRS = 4;
    private static final int MAX_COMPARISONS = 16_384;
    private static final int MAX_KEY = 256;

    private BundleKeyDifferences() {
    }

    public static String hint(TextFile base, Map<TextFile, Map<String, TextFiles.Entry>> entries) {
        Set<String> reference = entries.get(base).keySet();
        List<String> differences = new ArrayList<>();
        int remaining = MAX_COMPARISONS;
        for (Map.Entry<TextFile, Map<String, TextFiles.Entry>> entry : entries.entrySet()) {
            if (entry.getKey() == base) {
                continue;
            }
            Set<String> other = entry.getValue().keySet();
            List<String> missing = other.stream().filter(key -> !reference.contains(key)).toList();
            List<String> extra = reference.stream().filter(key -> !other.contains(key)).toList();
            for (String left : missing) {
                for (String right : extra) {
                    if (--remaining < 0 || differences.size() >= MAX_PAIRS) {
                        return format(differences);
                    }
                    String detail = difference(left, right);
                    if (!detail.isEmpty()) {
                        differences.add(entry.getKey().name() + " '" + left + "' и " + base.name()
                                + " '" + right + "' (" + detail + ")");
                    }
                }
            }
        }
        return format(differences);
    }

    private static String format(List<String> differences) {
        return differences.isEmpty() ? "" : " Сравните похожие ключи. " + String.join(". ", differences) + ".";
    }

    private static String difference(String left, String right) {
        int n = Math.min(left.length(), right.length());
        if (n < 5 || n > MAX_KEY || Math.abs(left.length() - right.length()) > 1) {
            return "";
        }
        int i = 0;
        while (i < n && left.charAt(i) == right.charAt(i)) {
            i++;
        }
        if (left.length() == right.length()) {
            if (i < n && left.regionMatches(i + 1, right, i + 1, n - i - 1)) {
                return hex(left, i) + " и " + hex(right, i);
            }
            return "";
        }
        String longer = left.length() > right.length() ? left : right;
        String shorter = left.length() > right.length() ? right : left;
        if (longer.regionMatches(i + 1, shorter, i, n - i)) {
            return "различие в позиции " + (i + 1) + ", символ " + hex(longer, i);
        }
        return "";
    }

    private static String hex(String key, int index) {
        return String.format(Locale.ROOT, "U+%04X", key.codePointAt(index));
    }
}
