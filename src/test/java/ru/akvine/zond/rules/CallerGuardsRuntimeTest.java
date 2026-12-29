package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;
import ru.akvine.zond.rules.logical.IndexWithoutLengthCheckRule;

import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

public class CallerGuardsRuntimeTest {
    private static final String SAMPLE = """
            package sample;
            public class Example {
                public static Object run() { return entry("%s", "%s"); }
                public static Object entry(String raw, String safe) { %s }
                private static Object read(String text) {
                    String alias = text;
                    return %s;
                }
                %s
            }
            """;

    public record Conversion(String operation, String guard, String good, String bad, String exception) {
        public static Conversion numeric(String operation, String pattern, String good, String bad) {
            return new Conversion(operation, "raw.matches(\"" + pattern + "\")", good, bad, "NumberFormatException");
        }

        public static Conversion text(String operation) {
            return new Conversion(operation, "raw.length() >= 5", "abcdef", "ab", "IndexOutOfBoundsException");
        }

        public String code(String body, String other, boolean broken) {
            String condition = broken ? "!raw.isEmpty()" : guard;
            return SAMPLE.formatted(bad, good, body, operation, other)
                    .replace("VALID", condition).replace("CATCH", broken ? "IllegalStateException" : exception)
                    .replace("VALUE", broken ? "raw" : "safe").replace("LITERAL", broken ? bad : good);
        }
    }

    @Test
    public void verifiesFormatRadixAndRangeOfTheActualArgument(@TempDir Path root) throws Exception {
        Map<String, String> samples = cases(List.of(
                Conversion.numeric("Byte.parseByte(alias)", "[0-9]{1,2}", "7", "300"),
                Conversion.numeric("Short.valueOf(alias)", "[0-9]{1,4}", "42", "40000"),
                Conversion.numeric("Integer.parseInt(alias)", "[0-9]{1,9}", "0", "9999999999"),
                Conversion.numeric("Long.parseLong(alias)", "[0-9]{1,18}", "1", "9999999999999999999"),
                Conversion.numeric("Integer.parseUnsignedInt(alias)", "[0-9]{1,9}", "22", "-1"),
                Conversion.numeric("Long.parseUnsignedLong(alias)", "[0-9]{1,19}", "5", "-2"),
                Conversion.numeric("Double.parseDouble(alias)", "[0-9]{1,6}", "42", "1x"),
                Conversion.numeric("Integer.valueOf(alias, 16)", "[0-9a-f]{1,7}", "a", "z"),
                Conversion.numeric("Integer.parseInt(alias, 2)", "[01]{1,12}", "10", "2")));
        verify(root, samples, RuleTests.checkProject(new UnhandledNumberFormatRule(), samples), NumberFormatException.class);
    }

    @Test
    public void verifiesTheExactUtf16WindowAndCatchBoundary(@TempDir Path root) throws Exception {
        Map<String, String> samples = cases(List.of(
                Conversion.text("alias.charAt(4)"),
                Conversion.text("alias.codePointBefore(5)"),
                Conversion.text("alias.codePointCount(0, 5)"),
                Conversion.text("alias.substring(alias.length() - 5)"),
                Conversion.text("alias.substring(1, 5)"),
                Conversion.text("alias.subSequence(0, 5)")));
        verify(root, samples, RuleTests.checkProject(new IndexWithoutLengthCheckRule(), samples), IndexOutOfBoundsException.class);
    }

    public static Map<String, String> cases(List<Conversion> conversions) {
        Map<String, String> samples = new LinkedHashMap<>();
        for (Conversion conversion : conversions) {
            for (boolean broken : List.of(true, false)) {
                String bridge = "private static Object pass(String value) { return read(value); }";
                add(samples, conversion, "if (VALID) { return read(raw); } return null;", "", broken);
                add(samples, conversion, "if (!(VALID)) { return null; } return pass(raw);", bridge, broken);
                add(samples, conversion, "String copy = raw; if (VALID) { return read(copy); } return null;", "", broken);
                add(samples, conversion, "if (valid(raw)) { return read(raw); } return null;",
                        "private static boolean valid(String raw) { return VALID; }", broken);
                add(samples, conversion, "if (" + conversion.guard() + ") { return read(raw); } return read(\"LITERAL\");",
                        "", broken);
                add(samples, conversion, "try { return pass(raw); } catch (CATCH ex) { return null; }", bridge, broken);
                add(samples, conversion, "return read(\"LITERAL\");",
                        "public static String read(int n, int m) { return null; }", broken);
                add(samples, conversion, "if (" + conversion.guard().replace("raw", "safe")
                        + ") { return read(VALUE); } return null;", "", broken);
                add(samples, conversion, "if (" + conversion.guard() + ") { return read(raw); } "
                        + (broken ? "java.util.function.Function<String, Object> fn = Example::read; return fn.apply(raw);"
                        : "return null;"), "", broken);
            }
        }
        return samples;
    }

    public static void add(Map<String, String> samples, Conversion conversion, String body, String helper, boolean broken) {
        String name = "ConversionCase" + samples.size() + (broken ? "Broken" : "Safe");
        samples.put("sample/" + name + ".java", conversion.code(body, helper, broken).replace("Example", name));
    }

    public static void verify(Path root, Map<String, String> samples, List<Violation> findings,
                              Class<? extends RuntimeException> expected) throws Exception {
        Set<String> files = findings.stream().map(issue -> issue.file().getFileName().toString()).collect(Collectors.toSet());
        assertThat(files).hasSize(findings.size());
        try (URLClassLoader loader = RuntimeSamples.compile(root, samples)) {
            for (String path : samples.keySet()) {
                String name = Path.of(path).getFileName().toString().replace(".java", "");
                Class<?> sample = loader.loadClass("sample." + name);
                boolean failed = false;
                try {
                    sample.getMethod("run").invoke(null);
                } catch (InvocationTargetException failure) {
                    assertThat(failure.getCause()).isInstanceOf(expected);
                    failed = true;
                }
                assertThat(failed).as(path).isEqualTo(name.endsWith("Broken"));
                assertThat(files.contains(name + ".java")).as(samples.get(path)).isEqualTo(failed);
            }
        }
    }

    @Test
    public void leavesAnOpenEntryAndADeferredCallbackUnproven() {
        String code = """
                public class Use {
                    public static int read(String text) { return Integer.parseInt(text); }
                    public static int valid() { return read("12"); }
                    public static java.util.function.Supplier<Integer> deferred(String text) {
                        try {
                            return () -> parse(text);
                        } catch (NumberFormatException ex) {
                            return () -> 0;
                        }
                    }
                    private static int parse(String value) { return Integer.parseInt(value); }
                }
                """;
        assertThat(RuleTests.check(new UnhandledNumberFormatRule(), code)).hasSize(2);
    }

    @Test
    public void distinguishesArrayStringAndCodePointFailures() {
        String code = """
                public class Use {
                    public static Object read(String text, int[] array, int i) {
                        try { text.substring(8); } catch (ArrayIndexOutOfBoundsException ignored) { return null; }
                        try { text.codePointCount(0, 10); } catch (StringIndexOutOfBoundsException ignored) { return null; }
                        try {
                            if (i >= 0 && i <= array.length) {
                                return array[i];
                            }
                        } catch (StringIndexOutOfBoundsException ignored) {
                            return null;
                        }
                        return null;
                    }
                }
                """;
        assertThat(RuleTests.check(new IndexWithoutLengthCheckRule(), code)).hasSize(3);
    }
}
