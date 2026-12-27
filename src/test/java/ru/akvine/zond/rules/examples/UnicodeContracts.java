package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;

public final class UnicodeContracts {
    private UnicodeContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                method(869,
                        "int[] count(String name)",
                        """
                        int[] counts = new int[26];
                        for (char c : name.toCharArray()) {
                            counts[c - 'a']++;
                        }
                        return counts;
                        """,
                        """
                        int[] counts = new int[26];
                        for (char c : name.toCharArray()) {
                            if (c >= 'a' && c <= 'z') {
                                counts[c - 'a']++;
                            }
                        }
                        return counts;
                        """),
                method(870,
                        "String label(String text)",
                        """
                        int n = text.codePointCount(0, text.length());
                        return text.substring(0, n);
                        """,
                        """
                        int n = text.codePointCount(0, text.length());
                        return text.substring(0, text.offsetByCodePoints(0, n));
                        """),
                method(871,
                        "String first(String s)",
                        """
                        if (s.isEmpty()) { return s; }
                        int cp = s.codePointAt(0);
                        return String.valueOf((char) cp);
                        """,
                        """
                        if (s.isEmpty()) { return s; }
                        int cp = s.codePointAt(0);
                        return Character.toString(cp);
                        """),
                method(872,
                        "int skip(String text)",
                        """
                        int p = 0;
                        while (text.charAt(p) == ' ' && p < text.length()) {
                            p++;
                        }
                        return p;
                        """,
                        """
                        int p = 0;
                        while (p < text.length() && text.charAt(p) == ' ') {
                            p++;
                        }
                        return p;
                        """));
    }
}
