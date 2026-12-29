package ru.akvine.zond.rules.examples;

import java.util.List;

public final class ValidationGroupExamples {
    private ValidationGroupExamples() {
    }

    public static List<RuleExample> cases() {
        String example = """
                import jakarta.validation.GroupSequence;
                interface Submit {}
                @GroupSequence({Submit.class})
                class Request {}
                """;
        return List.of(RuleExample.pair(1287, example, example.replace("{Submit", "{Request.class, Submit")));
    }
}
