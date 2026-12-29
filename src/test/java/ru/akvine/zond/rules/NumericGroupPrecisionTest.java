package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;

import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

public class NumericGroupPrecisionTest {
    private static final String TEMPLATE = """
            package digits;
            import java.util.regex.Pattern;
            public class Subject {
                private static final Pattern SIMPLE = Pattern.compile("^FIELD(:FIELD){COUNT}$");
                private static final Pattern EXTENDED = Pattern.compile("^FIELD(:FIELD){COUNT}/[0-9]+$");
                public static boolean valid(String text) {
                    return !text.isBlank() && (SIMPLE.matcher(text).matches() || EXTENDED.matcher(text).matches());
                }
                public static String encode(String input) {
                    if (input == null || input.isBlank() || !SIMPLE.matcher(input).matches()) { return null; }
                    String[] columns = input.split(":");
                    StringBuilder buffer = new StringBuilder();
                    for (String item : columns) { buffer.append(RENDER); }
                    return buffer.toString();
                }
                public static long read(String text) {
                    if (!valid(text)) { return -1; }
                    String[] fields = text.split("/");
                    return Long.parseLong(encode(fields[0]), BASE);
                }
            }
            """;
    private static final int READ_LINE = 19;

    public record Encoding(String expression, int base) {
    }

    public record Sample(String code, String input, boolean fails) {
    }

    public static String source(Encoding encoding, int groups) {
        return TEMPLATE.replace("FIELD", "[0-9]{1,2}").replace("COUNT", String.valueOf(groups - 1))
                .replace("RENDER", encoding.expression()).replace("BASE", String.valueOf(encoding.base()));
    }

    public static List<Sample> samples() {
        List<Sample> samples = new ArrayList<>();
        for (Encoding encoding : List.of(new Encoding("Integer.toBinaryString(Integer.valueOf(item))", 2),
                new Encoding("Long.toOctalString(Long.parseLong(item))", 8),
                new Encoding("Integer.toHexString(Integer.parseInt(item))", 16),
                new Encoding("Long.toString(Long.parseLong(item), 5)", 5))) {
            String safe = source(encoding, 3);
            String input = "88:88:88/12";
            samples.add(new Sample(safe, input, false));
            samples.add(new Sample(safe, "88:88:88", false));
            samples.add(new Sample(safe.replace("!valid(text)", "!valid(text) || !text.contains(\"/\")"), input, false));
            samples.add(new Sample(safe.replace("String[] columns = input.split(\":\");", "")
                    .replace("item : columns", "item : input.split(\":\")"), input, false));
            samples.add(new Sample(safe.replace("fields[0]", "text.split(\"/\")[0]"), input, false));
            samples.add(new Sample(safe.replace("fields[0]", "text"), input, true));
            samples.add(new Sample(safe.replace("fields[0]", "fields[1]"), input, true));
            samples.add(new Sample(safe.replace("text.split(\"/\");", "text.split(\"/\"); fields[0] = \"x\";"), input, true));
            samples.add(new Sample(safe.replace("input == null", "input.length() > 5"), input, true));
            samples.add(new Sample(safe.replace("new StringBuilder()", "new StringBuilder(\"!\")"), input, true));
            samples.add(new Sample(safe.replace("buffer.append(", "buffer.append('?'); buffer.append("), input, true));
            samples.add(new Sample(safe.replace("return buffer", "buffer.append('!'); return buffer"), input, true));
            samples.add(new Sample(source(encoding, 16), String.join(":", Collections.nCopies(16, "88")), true));
        }
        return samples;
    }

    @Test
    public void verifiesColumnsAndBuilderResultsAgainstJvm(@TempDir Path root) throws Exception {
        List<Sample> inputs = samples();
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < inputs.size(); i++) {
            String name = "Parts" + i;
            sources.put("digits/" + name + ".java", inputs.get(i).code().replace("Subject", name));
        }
        Map<String, List<Integer>> findings = RuleTests.checkProject(new UnhandledNumberFormatRule(), sources).stream()
                .collect(Collectors.groupingBy(issue -> issue.file().getFileName().toString(),
                        Collectors.mapping(Violation::line, Collectors.toList())));
        try (URLClassLoader loader = RuntimeSamples.compile(root, sources)) {
            for (int i = 0; i < inputs.size(); i++) {
                Sample test = inputs.get(i);
                String name = "Parts" + i;
                Class<?> sample = loader.loadClass("digits." + name);
                boolean failed = false;
                try {
                    Object result = sample.getMethod("read", String.class).invoke(null, test.input());
                    assertThat((Long) result).as(name).isPositive();
                } catch (InvocationTargetException error) {
                    assertThat(error.getCause()).as(name).isInstanceOf(NumberFormatException.class);
                    failed = true;
                }
                assertThat(failed).as(name).isEqualTo(test.fails());
                assertThat(findings.getOrDefault(name + ".java", List.of())).as(name)
                        .isEqualTo(failed ? List.of(READ_LINE) : List.of());
            }
        }
    }

    @Test
    public void verifiesPaddingLimitsAndPreservesUnknownOrMutableInputs() {
        String binary = "Integer.toBinaryString(Integer.parseInt(item))";
        String code = source(new Encoding("StringUtils.leftPad(" + binary + ", 8, \"0\")", 2), 4)
                .replace("package digits;", "import org.apache.commons.lang3.StringUtils;")
                .replace("[0-9]{1,2}", "[0-9]{1,3}");
        assertThat(RuleTests.lines(new UnhandledNumberFormatRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new UnhandledNumberFormatRule(), code.replace("leftPad", "rightPad"))).isEmpty();
        for (String changed : List.of(code.replace(", 8,", ", 16,"), code.replace("\"0\"", "\"2\""),
                code.replace("fields[0]), 2", "fields[0]), 3"), code.replace("leftPad", "other"),
                code.replace("new StringBuilder()", "new StringBuilder(\"bad\")"),
                code.replace("input.split(\":\")", "input.split(\":\", 2)"),
                code.replace("text.split(\"/\")", "text.split(\"/\", 1)"),
                code.replace("text.split(\"/\");", "text.split(\"/\"); consume(fields);"),
                code.replace("(:[0-9]{1,3}){3}/", "(:[0-9]{1,3}){4}/"),
                code.replace("public static String encode", "public String encode").replace("static long read", "long read"))) {
            assertThat(RuleTests.lines(new UnhandledNumberFormatRule(), changed)).as(changed).contains(READ_LINE);
        }
    }

    @Test
    public void distinguishesOverflowFromRejectedInputAndUnexpectedCharacters() {
        Encoding binary = new Encoding("Integer.toBinaryString(Integer.valueOf(item))", 2);
        String safe = source(binary, 4);
        String tooLong = source(binary, 16);
        String rejected = safe.replace("encode(fields[0])", "encode(text)");
        String corrupted = safe.replace("return buffer", "buffer.append('!'); return buffer");
        assertThat(RuleTests.check(new UnhandledNumberFormatRule(), rejected)).singleElement()
                .extracting(Violation::message).asString().contains("null", "NumberFormatException");
        assertThat(RuleTests.check(new UnhandledNumberFormatRule(), tooLong)).singleElement()
                .extracting(Violation::message).asString().contains("превысить диапазон").doesNotContain("null");
        assertThat(RuleTests.check(new UnhandledNumberFormatRule(), corrupted)).singleElement()
                .extracting(Violation::message).asString().contains("NumberFormatException").doesNotContain("null");
    }

    @Test
    public void thirtyTwoAndSixtyFourBitsFitOnlyUnsignedParsers() {
        String code = source(new Encoding("StringUtils.rightPad(Long.toHexString(Long.parseLong(item)), 4, '0')", 16), 4)
                .replace("package digits;", "import org.apache.commons.lang3.StringUtils;");
        String half = code.replace(", 4, '0'", ", 2, '0'").replace("Long.parseLong(encode", "Integer.parseInt(encode");
        assertThat(RuleTests.lines(new UnhandledNumberFormatRule(), code)).containsExactly(READ_LINE);
        assertThat(RuleTests.lines(new UnhandledNumberFormatRule(), half)).containsExactly(READ_LINE);
        assertThat(RuleTests.lines(new UnhandledNumberFormatRule(),
                code.replace("Long.parseLong(encode", "Long.parseUnsignedLong(encode"))).isEmpty();
        assertThat(RuleTests.lines(new UnhandledNumberFormatRule(),
                half.replace("Integer.parseInt(encode", "Integer.parseUnsignedInt(encode"))).isEmpty();
    }
}
