package ru.akvine.zond.rules;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.InvertedNullBranchRule;

import static org.assertj.core.api.Assertions.assertThat;

public class NullForwardingPrecisionTest {
    @ParameterizedTest
    @ValueSource(strings = {
            "return Objects.requireNonNull(text);",
            "return java.util.Objects.requireNonNull(text, \"label\");",
            "return requireNonNull(text);",
            "Objects.requireNonNull(text, () -> \"label\"); return text;",
            "return text.strip();",
            "return text.trim().toLowerCase();"
    })
    public void helperRequiresParameter(String helper) {
        assertThat(RuleTests.check(new InvertedNullBranchRule(), source(helper))).hasSize(1);
        assertThat(RuleTests.check(new InvertedNullBranchRule(),
                source(helper).replace("code == null", "code != null"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return Objects.requireNonNullElse(text, \"unknown\");",
            "return Objects.requireNonNull(\"default\", text);",
            "return text == null ? \"-\" : text.trim();",
            "if (text == null) { return \"-\"; } return Objects.requireNonNull(text);",
            "return Helper.requireNonNull(text);",
            "return String.valueOf(text);"
    })
    public void helperCanHandleNull(String helper) {
        assertThat(RuleTests.check(new InvertedNullBranchRule(), source(helper))).isEmpty();
    }

    private String source(String helper) {
        return """
                import java.util.Objects;
                import static java.util.Objects.requireNonNull;
                class Label {
                    private String use(String text) { %s }
                    public String label(String code) {
                        if (code == null) { return use(code); } else { return "other"; }
                    }
                }
                """.formatted(helper);
    }
}
