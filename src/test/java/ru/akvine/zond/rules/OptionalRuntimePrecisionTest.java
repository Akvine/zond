package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.EmptyOptionalAccessRule;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;

import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class OptionalRuntimePrecisionTest {
    private static final String FILLED = "Optional.of(\"a\")";
    private static final String EMPTY = "Optional.<String>empty()";
    private static final String TYPE = "Optional<String>";

    public record Route(String declarations, String expression, String access) {
        public Route(String declarations, String expression) {
            this(declarations, expression, ".get()");
        }

        public String java(String name, boolean filled, boolean saved) {
            String statement;
            if (saved && !access.isEmpty()) {
                String type = access.equals(".get()") ? "Optional<?>" : "Optional" + access.substring(6, access.length() - 2);
                statement = type + " saved = " + expression + "; return saved" + access + ";";
            } else {
                statement = "return (" + expression + ")" + access + ";";
            }
            return """
                    package probes;
                    import java.util.*;
                    import java.time.*;
                    import java.time.format.*;
                    import java.util.function.Supplier;
                    public class %s {
                        %s
                        public static Object run() {
                            %s
                        }
                    }
                    """.formatted(name, declarations, statement)
                    .replace("OWNER", name).replace("TYPE", TYPE).replace("FILLED", FILLED).replace("EMPTY", EMPTY)
                    .replace("OPTION", filled ? FILLED : EMPTY).replace("ENABLED", Boolean.toString(filled))
                    .replace("INDEX", filled ? "0" : "1").replace("KEY", filled ? "\"on\"" : "\"off\"")
                    .replace("NULLABLE", filled ? "\"a\"" : "null").replace("INPUT", filled ? "\"a\"" : "\"  \"")
                    .replace("DIGITS", filled ? "\"42\"" : "\"42x\"")
                    .replace("DATE", filled ? "\"2024-02-29\"" : "\"2023-02-29\"");
        }
    }

    public static List<Route> cases() {
        List<Route> samples = new ArrayList<>(List.of(
                new Route("private static TYPE value() { return OPTION; }", "value()"),
                new Route("private static TYPE relay(TYPE x) { return x; }", "relay(OPTION)"),
                new Route("private static TYPE relay(boolean ok) { if (!ok) { return EMPTY; } return FILLED; }"
                        + " private static TYPE route(boolean disabled) { return relay(!disabled); }", "route(!ENABLED)"),
                new Route("private static TYPE select(String s) { if (s == null || s.isBlank()) { return EMPTY; }"
                        + " return Optional.of(s); }", "select(INPUT)"),
                new Route("private static TYPE select(String s) { if (s == null) { return EMPTY; } String trimmed=s.trim();"
                        + " return trimmed.isEmpty() ? EMPTY : Optional.of(trimmed); }", "select(INPUT)"),
                new Route("private static TYPE select(String x) { return Optional.ofNullable(x); }", "select(NULLABLE)"),
                new Route("private static TYPE select(boolean ok) { TYPE v=EMPTY; if (ok) { v=FILLED; } return v; }",
                        "select(ENABLED)"),
                new Route("private static TYPE select(TYPE arg,boolean omit) { if (omit) { arg=EMPTY; } return arg; }",
                        "select(FILLED,!ENABLED)"),
                new Route("private static TYPE select(int i) { return switch(i) { case 0 -> FILLED; default -> EMPTY; }; }",
                        "select(INDEX)"),
                new Route("private static TYPE select(int i) { return i == 0 ? EMPTY : FILLED; }"
                        + " private static TYPE select(boolean b) { return b ? FILLED : EMPTY; }", "select(ENABLED)"),
                new Route("private static TYPE select(TYPE value, boolean flag) { return value.map(x -> flag ? x : null); }",
                        "select(FILLED, ENABLED)"),
                new Route("private static TYPE select(TYPE value, boolean flag) {"
                        + " return value.flatMap(x -> flag ? Optional.of(x) : EMPTY); }", "select(FILLED, ENABLED)"),
                new Route("private static TYPE select(TYPE value) { return value.filter(x -> x.length() == 1); }",
                        "select(Optional.of(INPUT))"),
                new Route("private static TYPE select(TYPE value) { return value.filter(String::isBlank); }",
                        "select(Optional.of(ENABLED ? \" \" : \"text\"))"),
                new Route("private static TYPE select(TYPE value) { return value.map(x -> x.toUpperCase(Locale.ROOT)); }",
                        "select(OPTION)"),
                new Route("private static TYPE select(String s) { return Optional.ofNullable(s)"
                        + ".map(String::strip).filter(value -> !value.isEmpty()); }", "select(INPUT)"),
                new Route("private static String clean(String s) { return s.isBlank() ? null : s.trim(); }"
                        + " private static TYPE read(String s) { return Optional.ofNullable(s).map(OWNER::clean); }", "read(INPUT)"),
                new Route("private static TYPE fallback() { return OPTION; }", "EMPTY.or(OWNER::fallback)"),
                new Route("private static TYPE fallback(TYPE x) { return EMPTY.or(() -> x); }", "fallback(OPTION)"),
                new Route("private static TYPE capture(TYPE x) { Supplier<TYPE> next = () -> x; return next.get(); }",
                        "capture(OPTION)"),
                new Route("private static TYPE select(TYPE x) { return x.stream().findFirst(); }", "select(OPTION)"),
                new Route("private static TYPE select(TYPE x) { return Optional.ofNullable(x.orElse(null)); }", "select(OPTION)"),
                new Route("private static TYPE select(TYPE x,TYPE y) { return Optional.ofNullable(x.orElseGet(() -> y.orElse(null))); }",
                        "select(EMPTY, OPTION)"),
                new Route("private static TYPE select(TYPE x) { String value=x.orElse(null); if (value==null) { return EMPTY; }"
                        + " return Optional.of(value); }", "select(OPTION)"),
                new Route("private static TYPE merge(TYPE a,TYPE b) { if (a.isEmpty()) { return b; } return a; }",
                        "merge(OPTION, EMPTY)"),
                new Route("private static TYPE merge(TYPE a,TYPE b) { if (a.isPresent()) { return a; } return b; }",
                        "merge(OPTION, EMPTY)"),
                new Route("private static TYPE find(String key) { return Map.of(\"on\",FILLED).getOrDefault(key,EMPTY); }",
                        "find(KEY)"),
                new Route("private static TYPE select(int index) { return List.of(FILLED,EMPTY).get(index); }", "select(INDEX)"),
                new Route("private static TYPE select(String a,String b,int i) { String[] values={a,b};"
                        + " return Optional.ofNullable(values[i]); }", "select(\"a\",null,INDEX)"),
                new Route("private static String pull(TYPE value) { TYPE alias=value; return alias.get(); }"
                        + " private static String relay(TYPE x) { return pull(x); }", "relay(OPTION)", ""),
                new Route("private static TYPE number(String s) { try { int x=Integer.parseInt(s.trim());"
                        + " return Optional.of(s); } catch (NumberFormatException failure) { return EMPTY; } }", "number(DIGITS)"),
                new Route("private static TYPE date(String s) { try { LocalDate.parse(s,DateTimeFormatter.ofPattern(\"uuuu-MM-dd\")"
                        + ".withResolverStyle(ResolverStyle.STRICT)); return Optional.of(s); }"
                        + " catch (DateTimeParseException failure) { return EMPTY; } }", "date(DATE)"),
                new Route("private static TYPE date(String s) { try { if (s.startsWith(\"2\")) { LocalDate.parse(s); }"
                        + " else { Long.parseLong(s); } return Optional.of(s); }"
                        + " catch (DateTimeParseException | NumberFormatException bad) { return EMPTY; } }", "date(DATE)")));
        for (String primitive : List.of("Int", "Long", "Double")) {
            String type = "Optional" + primitive;
            String value = "(ENABLED ? " + type + ".of(17) : " + type + ".empty())";
            String get = ".getAs" + primitive + "()";
            samples.add(new Route("private static " + type + " read(" + type + " arg) { return arg; }", "read(" + value + ")", get));
            samples.add(new Route("private static " + type + " read(boolean use) { return use ? " + type + ".of(3) : "
                    + type + ".empty(); }", "read(ENABLED)", get));
            samples.add(new Route("private static Object pull(" + type + " arg) { return arg" + get + "; }",
                    "pull(" + value + ")", ""));
        }
        return samples;
    }

    @Test
    public void verifiesOptionalAccessUsingJdkAndBothRules(@TempDir Path temp) throws Exception {
        verify(temp, cases());
    }

    public static void verify(Path temp, List<Route> samples) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        Map<String, Boolean> expected = new LinkedHashMap<>();
        for (Route route : samples) {
            for (boolean filled : List.of(true, false)) {
                for (boolean saved : List.of(false, true)) {
                    if (saved && route.access().isEmpty()) {
                        continue;
                    }
                    String name = "OptionCase" + sources.size();
                    sources.put("probes/" + name + ".java", route.java(name, filled, saved));
                    expected.put(name, !filled);
                }
            }
        }
        List<SourceFile> project = RuleTests.project(sources);
        List<Violation> findings = new ArrayList<>(new EmptyOptionalAccessRule().checkProject(project));
        OptionalMisuseRule rule = new OptionalMisuseRule();
        for (SourceFile source : project) {
            findings.addAll(rule.check(source));
        }
        Set<String> reported = new HashSet<>();
        for (Violation item : findings) {
            reported.add(item.file().getFileName().toString());
        }
        List<String> differences = new ArrayList<>();
        try (URLClassLoader loader = RuntimeSamples.compile(temp, sources)) {
            for (Map.Entry<String, Boolean> entry : expected.entrySet()) {
                String name = entry.getKey();
                boolean failed = false;
                try {
                    loader.loadClass("probes." + name).getMethod("run").invoke(null);
                } catch (InvocationTargetException failure) {
                    assertThat(failure.getCause()).isInstanceOf(NoSuchElementException.class);
                    failed = true;
                }
                String label = name + " " + sources.get("probes/" + name + ".java");
                assertThat(failed).as(label).isEqualTo(entry.getValue());
                if (reported.contains(name + ".java") != failed) {
                    differences.add(name + " failed=" + failed + " " + sources.get("probes/" + name + ".java"));
                }
            }
        }
        assertThat(differences).isEmpty();
    }
}
