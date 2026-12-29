package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;

import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

public class NumericCallerPrecisionTest {
    private static final String NPE = "NullPointerException";
    private static final String FORMAT = "NumberFormatException";
    private static final List<Operation> OPERATIONS = List.of(
            new Operation("Integer.parseInt(%s)", FORMAT),
            new Operation("Long.parseUnsignedLong(%s)", FORMAT),
            new Operation("Byte.valueOf(%s)", FORMAT),
            new Operation("Double.parseDouble(%s)", NPE),
            new Operation("Float.valueOf(%s)", NPE),
            new Operation("Integer.decode(%s)", NPE),
            new Operation("Long.parseLong(%s, 0, 1, 10)", NPE));

    public record Operation(String template, String nullError) {
    }

    public record Example(String start, String input, String prefix, String inner, String outer, boolean broken) {
        public void addTo(StringBuilder source, int index, Operation op) {
            String name = "parse" + index;
            String wrong = op.nullError().equals(NPE) ? FORMAT : NPE;
            String handler = broken ? wrong : op.nullError();
            String body = start + "return " + op.template().formatted(input) + ";";
            if (!inner.isEmpty()) {
                body = "try { " + body + " } catch (" + inner.replace("HANDLER", handler) + " e) { return null; }";
            }
            source.append("private static Object ").append(name).append("(String text, boolean enabled) { ")
                    .append(body).append(" }\n");
            if (outer.contains("RELAY")) {
                source.append("private static Object relay").append(index).append("(boolean flag, String raw) { ")
                        .append("String copy = raw; return ").append(name).append("(copy, flag); }");
            }
            source.append("\npublic static Object run").append(index).append("(boolean flag) { ")
                    .append((prefix + outer).replace("PARSE", name).replace("HANDLER", handler)
                            .replace("EXPECTED", op.nullError()).replace("RELAY", "relay" + index))
                    .append(" }\n");
        }
    }

    public static List<Example> examples() {
        List<Example> cases = new ArrayList<>();
        for (boolean broken : List.of(true, false)) {
            String raw = broken ? "null" : "\"1\"";
            String invalid = broken ? "\"?\"" : "\"1\"";
            String direct = "return PARSE(null, true);";
            String choice = "return PARSE(flag ? " + raw + " : \"1\", true);";
            String guard = broken ? "nonNull" : "isNull";
            cases.add(new Example("", "text", "", "", choice, broken));
            cases.add(new Example("", "text", "", "HANDLER", direct, broken));
            cases.add(new Example("", "text", "", "", "try { " + direct + " } catch (HANDLER e) { return null; }", broken));
            cases.add(new Example("", "text", "", "", "try { return RELAY(true, null); } catch (HANDLER e) { return null; }", broken));
            cases.add(new Example("if (!enabled) { return null; }", "text", "", "", "return RELAY(" + broken + ", null);", broken));
            cases.add(new Example("if (Objects." + guard + "(text)) { return null; }", "text", "", "", direct, broken));
            cases.add(new Example("if (text == null) { text = " + raw + "; }", "text", "", "", direct, broken));
            cases.add(new Example("String copy = text == null ? " + raw + " : text;", "copy", "", "", direct, broken));
            cases.add(new Example("", "enabled ? text : \"1\"", "", "", "return PARSE(null, " + broken + ");", broken));
            cases.add(new Example("", "text", "if (!flag) { try { " + direct + " } catch (EXPECTED e) { return null; } }",
                    "", "return PARSE(" + raw + ", true);", broken));
            cases.add(new Example("", "text", "String value = \"1\"; if (flag) { value = " + invalid + "; }",
                    "", "return RELAY(true, value);", broken));
            cases.add(new Example("", "text", "", "", "return PARSE(Optional.<String>empty().orElseGet(() -> "
                    + invalid + "), false);", broken));
            cases.add(new Example("if (" + (broken ? "" : "!") + "text.matches(\"[01]\")) { return null; }",
                    "text", "", "", "return PARSE(\"?\", false);", broken));
            cases.add(new Example("if (" + (broken ? "!" : "") + "\"?\".equalsIgnoreCase(text)) { return null; }",
                    "text", "", "", "return PARSE(\"?\", false);", broken));
            cases.add(new Example("", "text", "Supplier<Object> late; try { late = () -> PARSE(" + raw + ", true); }"
                    + " catch (EXPECTED e) { return null; }", "", "return late.get();", broken));
        }
        return cases;
    }

    @Test
    public void verifiesPrivateArgumentsAndCatchTypesAgainstJvm(@TempDir Path temp) throws Exception {
        List<Example> cases = examples();
        Map<String, String> samples = new LinkedHashMap<>();
        for (int i = 0; i < cases.size(); i++) {
            String name = "Caller" + i;
            StringBuilder source = new StringBuilder("package numbers;\nimport java.util.*;\n")
                    .append("import java.util.function.Supplier;\npublic class ").append(name).append(" {\n");
            for (int j = 0; j < OPERATIONS.size(); j++) {
                cases.get(i).addTo(source, j, OPERATIONS.get(j));
            }
            samples.put("numbers/" + name + ".java", source.append("}\n").toString());
        }
        Map<String, Violation> findings = RuleTests.checkProject(new UnhandledNumberFormatRule(), samples).stream()
                .collect(Collectors.toMap(issue -> issue.file().getFileName() + "#" + issue.line(), issue -> issue));
        try (URLClassLoader loader = RuntimeSamples.compile(temp, samples)) {
            for (int i = 0; i < cases.size(); i++) {
                String name = "Caller" + i;
                Class<?> sample = loader.loadClass("numbers." + name);
                for (int j = 0; j < OPERATIONS.size(); j++) {
                    String label = name + " " + OPERATIONS.get(j) + " " + cases.get(i);
                    String error = failure(sample, j);
                    assertThat(error != null).as(label).isEqualTo(cases.get(i).broken());
                    Violation issue = findings.remove(name + ".java#" + (5 + 3 * j));
                    if (error == null) {
                        assertThat(issue).as(label).isNull();
                    } else {
                        assertThat(issue).as(label).isNotNull();
                        assertThat(issue.message()).as(label).contains(error);
                    }
                }
            }
        }
        assertThat(findings).isEmpty();
    }

    public static String failure(Class<?> sample, int index) throws ReflectiveOperationException {
        for (boolean flag : List.of(false, true)) {
            try {
                sample.getMethod("run" + index, boolean.class).invoke(null, flag);
            } catch (InvocationTargetException failure) {
                return failure.getCause().getClass().getSimpleName();
            }
        }
        return null;
    }

    @Test
    public void preservesExternalUnknownPathsAndMixedInputs() {
        String code = """
                class Use {
                    private static int parse(String s) { return Integer.parseInt(s); }
                    public static int read(boolean flag) { return flag ? parse("1") : parse("?"); }
                }
                """;
        assertThat(RuleTests.check(new UnhandledNumberFormatRule(), code)).singleElement()
                .extracting(Violation::confidenceOrDefault).isEqualTo(Confidence.PROBABLE);
        String safe = code.replace("\"?\"", "\"2\"");
        assertThat(RuleTests.check(new UnhandledNumberFormatRule(), safe)).isEmpty();
        for (String changed : List.of(safe.replace("private", "public"),
                safe.replace("public static int read", "public java.util.function.Function<String, Integer> ref = Use::parse; public static int read"),
                safe.replace("return Integer", "s = external(); return Integer"))) {
            assertThat(RuleTests.check(new UnhandledNumberFormatRule(), changed)).as(changed).hasSize(1);
        }
    }
}
