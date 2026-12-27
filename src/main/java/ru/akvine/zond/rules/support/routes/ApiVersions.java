package ru.akvine.zond.rules.support.routes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** Стандартный SemanticApiVersionParser понимает от одного до трёх числовых компонентов. */
public final class ApiVersions {
    private static final Pattern SEMANTIC = Pattern.compile("[0-9]+(?:\\.[0-9]+){0,2}");

    private ApiVersions() {
    }

    public static Optional<String> semantic(String version, boolean mapping) {
        boolean baseline = mapping && version.endsWith("+");
        String text = baseline ? version.substring(0, version.length() - 1) : version;
        int offset = 0;
        while (offset < text.length() && !Character.isDigit(text.charAt(offset))) {
            offset++;
        }
        String digits = text.substring(offset);
        if (!SEMANTIC.matcher(digits).matches()) {
            return Optional.empty();
        }
        List<String> numbers = new ArrayList<>();
        for (String part : digits.split("\\.")) {
            try {
                numbers.add(Integer.toString(Integer.parseInt(part)));
            } catch (NumberFormatException overflow) {
                return Optional.empty();
            }
        }
        while (numbers.size() < 3) {
            numbers.add("0");
        }
        return Optional.of(String.join(".", numbers) + (baseline ? "+" : ""));
    }
}
