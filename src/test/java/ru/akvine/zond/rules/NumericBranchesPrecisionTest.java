package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

public class NumericBranchesPrecisionTest {
    private static final String FORMAT = "NumberFormatException";
    private static final String NPE = "NullPointerException";
    private static final List<Parser> PARSERS = List.of(
            new Parser("Byte.parseByte(%s)", FORMAT),
            new Parser("Integer.valueOf(%s)", FORMAT),
            new Parser("Integer.parseInt(%s)", FORMAT),
            new Parser("Long.parseUnsignedLong(%s)", FORMAT),
            new Parser("Long.parseLong(%s, 2)", FORMAT),
            new Parser("Double.parseDouble(%s)", NPE),
            new Parser("Float.valueOf(%s)", NPE),
            new Parser("Long.decode(%s)", NPE),
            new Parser("Integer.parseUnsignedInt(%s, 0, 1, 16)", NPE),
            new Parser("Long.parseLong(%s, 0, 1, 10)", NPE));

    public record Parser(String call, String nullError) {
    }

    public record Example(String body, String helpers, boolean fails) {
    }

    public static List<Example> examples() {
        List<Example> cases = new ArrayList<>();
        for (boolean broken : List.of(true, false)) {
            String absent = broken ? "(String) null" : "\"1\"";
            String invalid = broken ? "\"?\"" : "\"1\"";
            String helper = "private static String choose(boolean flag) { if (flag) { return " + absent + "; } return \"1\"; }";
            cases.add(new Example("String text = " + absent + "; return PARSE;", "", broken));
            cases.add(new Example("String text = b ? " + absent + " : \"1\"; return PARSE;", "", broken));
            cases.add(new Example("String text = choose(b); return PARSE;", helper, broken));
            cases.add(new Example("String text = choose(" + broken + "); return PARSE;",
                    "private static String choose(boolean flag) { return flag ? null : \"1\"; }", broken));
            cases.add(new Example("String text = bridge(" + broken + ", b); return PARSE;",
                    "private static String bridge(boolean first, boolean second) { return nested(first, second); }"
                            + "private static String nested(boolean enabled, boolean flag) { if (enabled && flag) { return null; }"
                            + " return \"1\"; }", broken));
            cases.add(new Example("String text = b ? null : \"1\"; String copy = text; if (copy "
                    + (broken ? "!=" : "==") + " null) { return null; } return PARSE;", "", broken));
            cases.add(new Example("String text = null; try { return PARSE; } catch (HANDLER error) { return 0; }", "", broken));
            cases.add(new Example("String text; if (b) { text = " + invalid + "; } else { text = \"1\"; } return PARSE;", "", broken));
            cases.add(new Example("String text = b ? null : \"1\"; if (text == null) { text = " + invalid + "; } return PARSE;", "", broken));
            cases.add(new Example("String initial = b ? null : \"0\"; String text = initial == null ? "
                    + invalid + " : initial; return PARSE;", "", broken));
            cases.add(new Example("String text = select(" + (broken ? 2 : 1) + "); return PARSE;",
                    "private static String select(int n) { return switch (n) { case 2 -> \"?\"; default -> \"0\"; }; }", broken));
            cases.add(new Example("String text = choose(" + (broken ? "null" : "\"0\"") + "); return PARSE;",
                    "private static String choose(String input) { return input == null ? \"?\" : input; }", broken));
            cases.add(new Example("String text = (b ? " + invalid + " : \"0\") + \"1\"; return PARSE;", "", broken));
            cases.add(new Example("String text = switch (n) { case 1 -> { if (b) { yield " + invalid
                    + "; } yield \"1\"; } default -> \"0\"; }; return PARSE;", "", broken));
            cases.add(new Example("String text = switch (n) { case 1 -> " + invalid
                    + "; case 2 -> null; default -> \"0\"; }; if (text == null) { return null; } return PARSE;", "", broken));
            cases.add(new Example("String text = Optional.ofNullable(b ? null : \"1\").orElse(" + invalid + "); return PARSE;", "", broken));
            cases.add(new Example("String text = Optional.ofNullable(b ? null : \"1\").orElseGet(() -> "
                    + invalid + "); return PARSE;", "", broken));
            cases.add(new Example("String text = Optional.ofNullable(b ? null : \"1\").orElseGet(Subject::backup); return PARSE;",
                    "private static String backup() { return " + invalid + "; }", broken));
            cases.add(new Example("String text = Objects.requireNonNullElse(b ? null : \"1\", " + invalid + "); return PARSE;", "", broken));
            cases.add(new Example("String text = Objects.requireNonNullElseGet(b ? null : \"1\", () -> "
                    + invalid + "); return PARSE;", "", broken));
        }
        return cases;
    }

    public static String source(Example example, String name) {
        StringBuilder text = new StringBuilder("package numeric;\nimport java.util.*;\npublic class " + name + " {\n");
        text.append(example.helpers()).append('\n');
        for (int i = 0; i < PARSERS.size(); i++) {
            Parser parser = PARSERS.get(i);
            String other = parser.nullError().equals(FORMAT) ? NPE : FORMAT;
            text.append("public static Object read").append(i).append("(boolean b, int n) { ")
                    .append(example.body().replace("Subject", name).replace("PARSE", parser.call().formatted("text"))
                            .replace("HANDLER", example.fails() ? other : parser.nullError()))
                    .append(" }\n");
        }
        return text.append("}\n").toString();
    }

    @Test
    public void verifiesFindingsAndExceptionTypesWithRealParsers(@TempDir Path root) throws Exception {
        List<Example> inputs = examples();
        Map<String, String> samples = new LinkedHashMap<>();
        for (int i = 0; i < inputs.size(); i++) {
            String name = "NumberCase" + i;
            samples.put("numeric/" + name + ".java", source(inputs.get(i), name));
        }
        List<Violation> findings = RuleTests.checkProject(new UnhandledNumberFormatRule(), samples);
        Map<String, Violation> byLocation = findings.stream().collect(Collectors.toMap(
                issue -> issue.file().getFileName() + "#" + issue.line(), issue -> issue));
        try (URLClassLoader loader = RuntimeSamples.compile(root, samples)) {
            for (int i = 0; i < inputs.size(); i++) {
                String name = "NumberCase" + i;
                Class<?> sample = loader.loadClass("numeric." + name);
                for (int j = 0; j < PARSERS.size(); j++) {
                    Method method = sample.getMethod("read" + j, boolean.class, int.class);
                    String failure = failure(method);
                    String description = PARSERS.get(j).call() + " " + inputs.get(i);
                    assertThat(failure != null).as(description).isEqualTo(inputs.get(i).fails());
                    Violation issue = byLocation.remove(name + ".java#" + (j + 5));
                    if (failure == null) {
                        assertThat(issue).as(description).isNull();
                    } else {
                        assertThat(issue).as(description).isNotNull();
                        assertThat(issue.message()).as(description).contains(failure);
                    }
                }
            }
        }
        assertThat(byLocation).isEmpty();
    }

    public static String failure(Method method) throws IllegalAccessException {
        for (boolean flag : List.of(true, false)) {
            for (int n = 0; n < 3; n++) {
                try {
                    method.invoke(null, flag, n);
                } catch (InvocationTargetException error) {
                    return error.getCause().getClass().getSimpleName();
                }
            }
        }
        return null;
    }

    @Test
    public void canExplainTheReturnOfNullWithoutCopyingInputValues() {
        String code = """
                class Address {
                    public static long read(boolean supported) {
                        return Long.parseLong(bits(supported), 2);
                    }
                    private static String bits(boolean supported) {
                        if (!supported) { return null; }
                        return "1010";
                    }
                }
                """;
        UnhandledNumberFormatRule rule = new UnhandledNumberFormatRule();
        assertThat(RuleTests.check(rule, code)).singleElement().satisfies(issue -> {
            assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.PROBABLE);
            assertThat(issue.message()).contains("null", FORMAT).doesNotContain("1010");
            assertThat(issue.steps()).isEmpty();
        });
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, code)).singleElement().satisfies(issue ->
                assertThat(issue.steps()).extracting(Violation.Step::line).containsExactly(6, 3));
    }

    @Test
    public void overloadedValueOfMayBoxANumberWithoutParsingAnyText() {
        String code = """
                class Numbers {
                    public Integer parse(int n) { return Integer.valueOf(switch (n) { case 0 -> "?"; default -> "0"; }); }
                    public Integer box(int n) { return Integer.valueOf(switch (n) { case 0 -> -1; default -> 0; }); }
                }
                """;
        assertThat(RuleTests.lines(new UnhandledNumberFormatRule(), code)).containsExactly(2);
    }

    @Test
    public void onlyIdenticalValidatedInputsExcludeTheFallbackBranch() {
        String code = """
                import java.util.Objects;
                class Amount {
                    private static final String VALID = "^[0-9]{1,2}$";
                    private static String orNull(String s) {
                        if (s == null || s.isBlank() || !s.matches(VALID)) { return null; }
                        return "1";
                    }
                    private static String orBad(String s) { return s.matches(VALID) ? "2" : "bad"; }
                    private static String orEmpty(String s) {
                        if (Objects.nonNull(s) && s.matches(VALID)) { return "3"; }
                        return "";
                    }
                    public static double read(String text, String other) {
                        if (!text.matches(VALID)) { return 0; }
                        return Double.parseDouble(orNull(text)) + Double.parseDouble(orBad(text)) + Integer.decode(orEmpty(text));
                    }
                }
                """;
        assertThat(RuleTests.lines(new UnhandledNumberFormatRule(), code)).isEmpty();
        for (String changed : List.of(code.replace("!text.matches(VALID)", "!other.matches(VALID)"),
                code.replace("!text.matches(VALID)", "!text.matches(VALID) && !text.matches(\"[A-Z]+\")"),
                code.replace("!text.matches(VALID)", "!text.matches(\"[0-9]+\")"))) {
            assertThat(RuleTests.check(new UnhandledNumberFormatRule(), changed)).as(changed)
                    .extracting(Violation::message).hasSize(3).filteredOn(message -> message.contains(NPE)).hasSize(1);
        }
        assertThat(RuleTests.check(new UnhandledNumberFormatRule(), code.replace("[0-9]{1,2}", "[0-9 ]+")))
                .singleElement().extracting(Violation::message).asString().contains(NPE);
        assertThat(RuleTests.check(new UnhandledNumberFormatRule(), code.replace("[0-9]{1,2}", "[0-9]*")))
                .singleElement().extracting(Violation::message).asString().contains(NPE);
    }
}
