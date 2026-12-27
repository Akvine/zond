package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;

import static org.assertj.core.api.Assertions.assertThat;

public class NumericCallSitePrecisionTest {
    private final UnhandledNumberFormatRule rule = new UnhandledNumberFormatRule();

    private static final String COLUMNS = """
            import java.util.regex.Pattern;
            class Codes {
                private static final String FORMAT = "%s";
                private static Pattern pattern = Pattern.compile(FORMAT);
                public void parse(String text) {
                    if (text == null || !pattern.matcher(text).matches()) { return; }
                    String[] fields = text.split("\\\\.");
                    for (String part : fields) {
                        consume(Integer.valueOf(part));
                    }
                }
            }
            """;

    private static final String PREDICATE = """
            import io.jmix.ui.component.*;
            class Form {
                private TextField<String> field;
                private TextField<String> other;
                public int save() {
                    if (!checked()) { return 0; }
                    return Integer.valueOf(field.getValue());
                }
                private boolean checked() { return valid(field.getValue()); }
                private boolean valid(String text) {
                    if (text.length() == 0) { return false; }
                    try {
                        int number = Integer.parseInt(text);
                        return number >= 0;
                    } catch (NumberFormatException error) { return false; }
                }
            }
            """;

    private static final String CALLERS = """
            class Importer {
                private double convert(String value) { return Double.valueOf(value); }
                private double map(String input) { return convert(input); }
                public double load(String source) {
                    try { return map(source); }
                    catch (IllegalArgumentException ex) { return 0; }
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"([01]?\\d\\d?|2[0-4]\\d|25[0-5])\\.([1-9]\\d?|0)",
            "^\\d{1,2}(?:\\.\\d{1,3}){2}$", "(?:1|22)\\.3", "\\d{1,9}(\\.\\d{1,9})*"})
    public void boundedNumericFieldsStaySafeInAnEnhancedLoop(String pattern) {
        String source = COLUMNS.formatted(pattern.replace("\\", "\\\\"));
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("for (String", "fields[0] = other(); for (String"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("consume(", "part = other(); consume("))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace(".matches()", ".find()"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\d+\\.\\d", "\\d\\.\\d{10}", "\\d\\.\\d?\\.\\d", "\\.\\d", "\\d.\\d",
            "\\d\\.a", "\\d\\.\\d|", "\\d(?:\\.\\.){1,3}\\d", "\\d(?:\\.\\d?)?\\.\\d", "\\d[^a]\\d"})
    public void rejectsUnboundedEmptyOrMixedFields(String pattern) {
        assertThat(RuleTests.lines(rule, COLUMNS.formatted(pattern.replace("\\", "\\\\")))).hasSize(1);
    }

    @Test
    public void privateBooleanGuardMustRejectEveryFailedParseOfTheSameValue() {
        assertThat(RuleTests.lines(rule, PREDICATE)).isEmpty();
        assertThat(RuleTests.lines(rule, PREDICATE.replace("valid(field.", "valid(other."))).hasSize(1);
        assertThat(RuleTests.lines(rule, PREDICATE.replace("!checked()", "checked()"))).hasSize(1);
        assertThat(RuleTests.lines(rule, PREDICATE.replace("error) { return false", "error) { return true"))).hasSize(1);
        assertThat(RuleTests.lines(rule, PREDICATE.replace("Integer.parseInt", "Long.parseLong"))).hasSize(1);
        assertThat(RuleTests.lines(rule, PREDICATE.replace("return Integer", "field.setValue(next()); return Integer"))).hasSize(1);
        assertThat(RuleTests.lines(rule, PREDICATE.replace("return Integer", "reset(); return Integer"))).hasSize(1);
        assertThat(RuleTests.lines(rule, PREDICATE.replace("io.jmix.ui.component", "not.jmix.controls")
                .replace("Integer.valueOf", "Integer.parseInt"))).hasSize(1);
        assertThat(RuleTests.lines(rule, PREDICATE.replace("save()", "save(String s)")
                .replace("!checked()", "!valid(s)").replace("Integer.valueOf(field.getValue())", "Integer.valueOf(s)"))).isEmpty();
    }

    @Test
    public void everyCallerMustCatchTheExceptionSynchronously() {
        assertThat(RuleTests.lines(rule, CALLERS)).isEmpty();
        assertThat(RuleTests.lines(rule, CALLERS.replace("private double map", "public double map"))).hasSize(1);
        assertThat(RuleTests.lines(rule, CALLERS.replace("IllegalArgumentException", "IllegalStateException"))).hasSize(1);
        assertThat(RuleTests.lines(rule, CALLERS.replace("try {", "if (first) { return convert(source); } try {"))).hasSize(1);
        assertThat(RuleTests.lines(rule, CALLERS.replace("return map(source);",
                "executor.execute(() -> map(source)); return 0;"))).hasSize(1);
        assertThat(RuleTests.lines(rule, CALLERS.replace("try {", "register(this::map); try {"))).hasSize(1);
    }

    @Test
    public void commonsCreatableDoesNotProveIntegerFormat() {
        String source = """
                import org.apache.commons.lang3.math.NumberUtils;
                class Amount {
                    public long read(String text) {
                        if (NumberUtils.isCreatable(text)) { return Long.valueOf(text); }
                        return 0;
                    }
                }
                """;
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(issue ->
                assertThat(issue.toString()).contains("isCreatable", "1.5"));
    }
}
