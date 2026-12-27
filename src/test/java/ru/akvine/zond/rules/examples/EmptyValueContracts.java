package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;

public final class EmptyValueContracts {
    private EmptyValueContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                method(847,
                        "int length()",
                        "return java.util.stream.Stream.of((String) null).findFirst().orElse(\"\").length();",
                        "return java.util.stream.Stream.ofNullable((String) null).findFirst().orElse(\"\").length();"));
    }
}
