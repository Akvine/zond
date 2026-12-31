package ru.akvine.zond.rules.examples;

import java.util.List;

public final class StreamSelectionExamples {
    private StreamSelectionExamples() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                RuleExample.method(1312, "java.util.Optional<String> first()",
                        "return java.util.Arrays.asList(\"first\", null).parallelStream().findFirst();",
                        "return java.util.Arrays.asList(\"first\", null).parallelStream().filter(java.util.Objects::nonNull).findFirst();"));
    }
}
