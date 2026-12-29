package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.security.LogInjectionRule;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

public class LogValidationPrecisionTest {
    private static final String INPUT = """
            import jakarta.validation.Valid;
            import jakarta.validation.constraints.Pattern;
            import org.springframework.validation.annotation.Validated;
            import org.springframework.validation.BindingResult;
            import org.springframework.web.bind.annotation.*;
            import org.slf4j.Logger;
            public class Endpoint {
                public interface Strict {}
                public interface Edit extends Strict {}
                public interface Create {}
                public static final class Input {
                    @Pattern(regexp="[a-z]+") private String text;
                    public String getText() { return text; }
                    public void setText(String value) { text=value; }
                    public String toString() { return text; }
                }
                public static final class Nested {
                    @Valid private Input item;
                    public Input getItem() { return item; }
                    public String toString() { return item.toString(); }
                }
            """;

    public static List<Integer> check(String signature, String body) {
        String source = INPUT + "    @PostMapping public void report(Logger log," + signature + ") {\n"
                + body + "\n    }\n}\n";
        int start = (int) INPUT.lines().count() + 1;
        return RuleTests.lines(new LogInjectionRule(), source).stream().map(line -> line - start).toList();
    }

    @Test
    public void validationMustExcludeBothCharactersForTheActiveGroups() {
        String template = """
                import jakarta.validation.constraints.Pattern;
                import org.springframework.validation.annotation.Validated;
                import org.springframework.web.bind.annotation.*;
                @Validated public class Endpoint {
                    public interface Create {}
                    public interface Strict {}
                    public interface Edit extends Strict {}
                    @PostMapping @Validated(Edit.class)
                    public void run(org.slf4j.Logger log, @RequestParam ANNOTATIONS String input) {
                        log.info("{}", input);
                    }
                }
                """;
        String restricted = "@Pattern(regexp=\"[a-z]+\", groups=Strict.class)";
        String inactive = "@Pattern(regexp=\"[a-z]+\", groups=Create.class)";
        String cr = "@Pattern(regexp=\"[^\\\\r]*\", groups=Strict.class)";
        String lf = "@Pattern(regexp=\"[^\\\\n]*\", groups=Strict.class)";
        for (String safe : List.of(restricted, cr + " " + lf, "@Pattern.List({" + cr + "," + lf + "})")) {
            assertThat(RuleTests.lines(new LogInjectionRule(), template.replace("ANNOTATIONS", safe))).isEmpty();
        }
        for (String unsafe : List.of(inactive, cr, lf, "@Pattern.List({" + cr + "," + inactive + "})",
                "@Pattern(regexp=\"[a-z]+\")", "@Pattern(regexp=\".*\",flags=Pattern.Flag.DOTALL,groups=Edit.class)")) {
            assertThat(RuleTests.lines(new LogInjectionRule(), template.replace("ANNOTATIONS", unsafe))).containsExactly(10);
        }
        String unvalidated = template.replace("@Validated public", "public").replace("@Validated(Edit.class)", "");
        assertThat(RuleTests.lines(new LogInjectionRule(), unvalidated.replace("ANNOTATIONS", restricted))).containsExactly(10);
    }

    @Test
    public void directConstraintsAgreeWithTheAlphabetOfTheJdkMatcher() {
        List<String> patterns = List.of("[^\\r\\n]*", "[^\\r]*", "[0-9]+", "\\D+", "[A-Za-z]+", "[A-Za-z\\s]+",
                ".*", "[\\s\\S]*", "\\S+", "\\s*", "^(?:[a-z]+|[0-9]+)$", "^(?:[a-z]+|\\s+)$", "[a-z]\\s",
                "\\w{1,32}", "\\W{1,32}", "[^\\p{Cntrl}]+", "[^\\p{Digit}]+", "demo|abc|A12", "demo|abc|a\\n");
        List<String> multiline = List.of("a\nb", "a\rb", "\r", "\n", "a\n", "a\r", "\r\n", "A\n", "\n\n");
        StringBuilder source = new StringBuilder(INPUT);
        List<Integer> expected = new ArrayList<>();
        int first = (int) INPUT.lines().count() + 1;
        for (int i = 0; i < patterns.size(); i++) {
            String regex = patterns.get(i);
            source.append("@PostMapping @Validated public void report").append(i)
                    .append("(Logger log,@RequestParam @Pattern(regexp=\"").append(regex.replace("\\", "\\\\"))
                    .append("\") String item){ log.info(\"{}\",item); }\n");
            if (multiline.stream().anyMatch(Pattern.compile(regex).asMatchPredicate())) {
                expected.add(first + i);
            }
        }
        assertThat(RuleTests.lines(new LogInjectionRule(), source.append("}\n").toString()))
                .containsExactlyInAnyOrderElementsOf(expected);
    }

    @ParameterizedTest
    @CsvSource({"Input,body.getText()", "Input,body", "Nested,body.getItem().getText()", "Nested,body"})
    public void bindingErrorsKeepRejectedValuesVisible(String type, String value) {
        String verified = "@RequestBody @Valid " + type + " body";
        String sink = "log.info(\"{}\", " + value + ");";
        assertThat(check(verified, sink)).isEmpty();
        assertThat(check(verified.replace("@Valid", ""), sink)).containsExactly(1);
        assertThat(check(verified + ", BindingResult errors",
                sink + "\nif(errors.hasErrors()){\n" + sink + "\nreturn;\n}\n" + sink)).containsExactly(1, 3);
    }

    @Test
    public void validationIsNotTransitiveWithoutCascade() {
        String source = INPUT.replace("@Valid private Input", "private Input") + """
                    @PostMapping public void post(Logger log,@Valid @RequestBody Nested body) {
                        log.info("{}", body);
                        log.info("{}", body.getItem().getText());
                    }
                }
                """;
        int start = (int) INPUT.lines().count() + 2;
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactly(start, start + 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"body.setText(patch);", "Input copy=body;copy.setText(patch);", "body.text=patch;"})
    public void laterMutationCanInvalidateTheConstraint(String mutation) {
        String code = """
                log.info("{}",body.getText());
                UPDATE
                log.info("{}",body);
                log.info("{}",body.getText());
                """.replace("UPDATE", mutation);
        assertThat(check("@Valid @RequestBody Input body, @RequestParam String patch", code)).containsExactly(3, 4);
    }

    @Test
    public void nestedWriteAndStableSnapshotAreDistinguished() {
        String code = """
                String original=body.getItem().getText();
                body.getItem().setText(patch);
                log.info("{}",body);
                log.info("{}",body.getItem().getText());
                log.info("{}",original);
                """;
        assertThat(check("@Valid @RequestBody Nested body, @RequestParam String patch", code)).containsExactly(3, 4);
    }

    @Test
    public void savedObjectReferencesStillObserveLaterUpdates() {
        String code = """
                Input alias=body;
                String original=alias.getText();
                body.setText(patch);
                log.info("{}",alias);
                log.info("{}",original);
                log.info("{}",alias.getText());
                """;
        assertThat(check("@Valid @RequestBody Input body, @RequestParam String patch", code)).containsExactly(4, 6);
    }
}
