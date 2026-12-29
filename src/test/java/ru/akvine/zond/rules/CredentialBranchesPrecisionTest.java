package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.HardcodedCredentialsRule;
import ru.akvine.zond.rules.support.privacy.CredentialText;
import ru.akvine.zond.rules.support.privacy.ReportValues;
import ru.akvine.zond.models.ScanContext;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

public class CredentialBranchesPrecisionTest {
    private static final String MARKER = "SampleOnly!824R";
    private static final String EXTERNAL = "${INPUT}";
    private static final List<String> DESTINATIONS = List.of(
            "String password = INPUT; return password;",
            "Properties props = new Properties(); props.setProperty(\"db.password\", INPUT); return props.getProperty(\"db.password\");",
            "PasswordAuthentication auth = new PasswordAuthentication(\"fixture\", (INPUT).toCharArray()); return new String(auth.getPassword());");

    public record Scenario(String setup, String input, String helper, boolean exposed) {
        public String source(String name) {
            StringBuilder code = new StringBuilder("package probes;\nimport java.util.*;\nimport java.net.PasswordAuthentication;\n")
                    .append("import java.util.function.Supplier;\npublic class ").append(name).append(" {\n")
                    .append(helper).append('\n');
            for (int i = 0; i < DESTINATIONS.size(); i++) {
                code.append("public static String read").append(i).append("(boolean flag, int mode, String remote) {\n")
                        .append(setup).append('\n').append(DESTINATIONS.get(i).replace("INPUT", input)).append("\n}\n");
            }
            return code.append("}\n").toString().replace("Owner::", name + "::")
                    .replace("MARK", "\"" + MARKER + "\"").replace("REF", "\"" + EXTERNAL + "\"");
        }
    }

    public static List<Scenario> cases() {
        List<Scenario> samples = new ArrayList<>();
        for (boolean exposed : List.of(true, false)) {
            String candidate = exposed ? "MARK" : "remote";
            String index = exposed ? "1" : "0";
            String condition = exposed ? "flag" : "!flag";
            String key = exposed ? "\"a\"" : "\"b\"";
            String argument = exposed ? "null" : "REF";
            String first = "(flag ? \"SampleOnly!\" : remote)";
            String second = "(" + condition + " ? \"824R\" : remote)";
            samples.add(new Scenario("String copy = flag ? " + candidate + " : remote;", "copy", "", exposed));
            samples.add(new Scenario("String value = MARK; value = " + candidate + ";", "value", "", exposed));
            samples.add(new Scenario("String value; if (flag) { value = " + candidate + "; } else { value = remote; }", "value", "", exposed));
            samples.add(new Scenario("String value = MARK; if (" + !exposed + ") { value = remote; }", "value", "", exposed));
            samples.add(new Scenario("", "switch(mode) { case 1 -> { if(flag) { yield " + candidate + "; } yield remote; } default -> remote; }", "", exposed));
            samples.add(new Scenario("", "lookup(" + key + ", remote)", "private static String lookup(String k, String value) { "
                    + "switch(k) { case \"a\": return MARK; default: return value; } }", exposed));
            samples.add(new Scenario("", "lookup(" + exposed + ", remote)", "private static String lookup(boolean use, String value) { "
                    + "String local = value; if (use) { local = MARK; } return local; }", exposed));
            samples.add(new Scenario("", "lookup(" + argument + ")", "private static String lookup(String s) { "
                    + "if (s == null) { return MARK; } return s; }", exposed));
            samples.add(new Scenario("", "lookup(flag, remote)", "private static String lookup(boolean flag, String remote) { "
                    + "if (!flag) { return REF; } return " + candidate + "; }", exposed));
            samples.add(new Scenario("", "lookup(" + index + ", remote)", "private static String lookup(int k, String src) { "
                    + "return List.of(src, MARK).get(k); }", exposed));
            samples.add(new Scenario("String[] items = { remote, MARK };", "items[" + index + "]", "", exposed));
            samples.add(new Scenario("String[] items = { remote, MARK }; String[] other = items; other[1] = " + candidate + ";",
                    "items[1]", "", exposed));
            samples.add(new Scenario("String[] items = { remote, MARK };", "List.of(items).get(" + index + ")", "", exposed));
            samples.add(new Scenario("Map<String, String> map = Map.of(\"a\", MARK, \"b\", remote);", "map.get(" + key + ")", "", exposed));
            samples.add(new Scenario("Map<String, String> map = Map.of(\"b\", remote);", "map.getOrDefault(" + key + ", MARK)", "", exposed));
            samples.add(new Scenario("Supplier<String> fetch = () -> " + candidate + ";", "fetch.get()", "", exposed));
            samples.add(new Scenario("", "Optional.<String>empty().orElseGet(() -> { if (flag) { return " + candidate
                    + "; } return remote; })", "", exposed));
            samples.add(new Scenario("", "Optional.ofNullable(" + argument + ").orElseGet(Owner::fallback).toString()",
                    "private static String fallback() { return MARK; }", exposed));
            samples.add(new Scenario("", "Objects.requireNonNullElseGet(" + argument + ", Owner::fallback)",
                    "private static String fallback() { return MARK; }", exposed));
            samples.add(new Scenario("", first + " + " + second, "", exposed));
            samples.add(new Scenario("", first + ".concat(" + second + ")", "", exposed));
            samples.add(new Scenario("", first + ".strip() + " + second + ".trim()", "", exposed));
            samples.add(new Scenario("", "String.join(\"\", " + first + ", " + second + ")", "", exposed));
            samples.add(new Scenario("", "String.format(\"%2$s%1$s\", " + second + ", " + first + ")", "", exposed));
            samples.add(new Scenario("", "\"%s%s\".formatted(" + first + ", " + second + ")", "", exposed));
            samples.add(new Scenario("boolean same = flag; String a = " + first + ";", "a + " + second.replace("flag", "same"), "", exposed));
            samples.add(new Scenario("if (!flag) { return remote; }", condition + " ? MARK : remote", "", exposed));
            samples.add(new Scenario("String v = flag ? MARK : remote; if (!(" + condition + ")) { return remote; }", "v", "", exposed));
            samples.add(new Scenario("String v = flag ? MARK : remote; if (!(" + condition + ")) { v = remote; }", "v", "", exposed));
            samples.add(new Scenario("String a = switch(mode) { case 1 -> \"SampleOnly!\"; default -> remote; };"
                    + "String b = switch(mode) { case " + index + " -> \"824R\"; default -> remote; };", "a + b", "", exposed));
            samples.add(new Scenario("if (remote == null) { return \"\"; }", "Optional.<String>ofNullable("
                    + (exposed ? "null" : "remote") + ").orElse(MARK)", "", exposed));
        }
        return samples;
    }

    @Test
    public void verifiesAllSelectionsAcrossThreeDestinations(@TempDir Path temp) throws Exception {
        List<Scenario> examples = cases();
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < examples.size(); i++) {
            String name = "Config" + i;
            sources.put("probes/" + name + ".java", examples.get(i).source(name));
        }
        Map<String, Violation> findings = RuleTests.checkProject(new HardcodedCredentialsRule(), sources).stream()
                .collect(Collectors.toMap(item -> item.file().getFileName() + "#" + item.line(), item -> item));
        try (URLClassLoader loader = RuntimeSamples.compile(temp, sources)) {
            for (int i = 0; i < examples.size(); i++) {
                String name = "Config" + i;
                Class<?> sample = loader.loadClass("probes." + name);
                for (int j = 0; j < DESTINATIONS.size(); j++) {
                    String label = name + " " + j + " " + examples.get(i);
                    boolean selected = reachesMarker(sample, j);
                    assertThat(selected).as(label).isEqualTo(examples.get(i).exposed());
                    Violation issue = findings.remove(name + ".java#" + (9 + 4 * j));
                    if (selected) {
                        assertThat(issue).as(label).isNotNull();
                        assertThat(issue.reportMessage()).doesNotContain(MARKER, "SampleOnly", "824R");
                    } else {
                        assertThat(issue).as(label).isNull();
                    }
                }
            }
        }
        assertThat(findings).isEmpty();
    }

    public static boolean reachesMarker(Class<?> sample, int index) throws ReflectiveOperationException {
        for (boolean flag : List.of(true, false)) {
            for (int mode = 0; mode < 3; mode++) {
                Object returned = sample.getMethod("read" + index, boolean.class, int.class, String.class)
                        .invoke(null, flag, mode, EXTERNAL);
                if (MARKER.equals(returned)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Test
    public void protectsEveryReachableAlternativeInUnrelatedReports(@TempDir Path root) {
        String code = """
                class Access {
                    public void configure(boolean active, int role) {
                        String input = switch (role) {
                            case 0 -> "SampleOnly!824R";
                            case 1 -> "OtherFixture!723";
                            default -> active ? "SecondMarker!291" : System.getenv("REMOTE");
                        };
                        client.setPassword(input);
                    }
                }
                """;
        ScanContext context = new ScanContext(root, RuleTests.project(Map.of("Access.java", code)), List.of(), List.of());
        ReportValues values = new ReportValues(context);
        String raw = "SampleOnly!824R, OtherFixture!723, SecondMarker!291, OtherFixture!724";
        assertThat(values.mask(raw)).isEqualTo("[скрыто], [скрыто], [скрыто], OtherFixture!724");
        assertThat(new CredentialText.Constant(MARKER).toString()).doesNotContain(MARKER);
    }
}
