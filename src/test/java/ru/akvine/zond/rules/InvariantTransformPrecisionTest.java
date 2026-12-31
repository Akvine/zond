package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.ExpensiveSortKeyRule;
import ru.akvine.zond.rules.performance.InvariantTransformRule;
import ru.akvine.zond.rules.performance.RepeatedComputationRule;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class InvariantTransformPrecisionTest {
    private final InvariantTransformRule rule = new InvariantTransformRule();

    @Test
    public void nestedCallbacksHaveDifferentInvariantInputs() {
        String code = """
                import java.util.*;
                class Headers {
                    public void format(Map<String,String> headers, List<String> banned) {
                        headers.forEach((key, value) -> {
                            boolean found = banned.stream().anyMatch(pattern ->
                                    key.toLowerCase().contains(pattern.toLowerCase()) ||
                                    key.toLowerCase().startsWith(pattern.strip()));
                        });
                    }
                }
                """;
        assertThat(RuleTests.check(rule, code)).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(6);
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(issue.message()).contains("локаль");
        });
        assertThat(RuleTests.check(new RepeatedComputationRule(), code)).isEmpty();
    }

    @Test
    public void comparatorSeparatesTheSharedThresholdFromPerRowKeys() {
        String code = """
                import java.util.*;
                class Orders {
                    public void order(List<String> rows, String limit) {
                        rows.sort(Comparator.comparingInt(row -> Integer.parseInt(limit.strip())));
                        rows.sort(Comparator.comparingInt(row -> Integer.parseInt(row.strip())));
                        rows.sort(Comparator.comparingInt(row -> Integer.parseInt(row) / Integer.parseInt(limit)));
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, code)).containsExactly(4, 6);
        assertThat(RuleTests.lines(new ExpensiveSortKeyRule(), code)).containsExactly(5, 6);
    }

    @Test
    public void resolvesPureWrappersAcrossFilesButRejectsChangingState() {
        Map<String, String> sources = Map.of("Formats.java", """
                import java.time.*;
                public class Formats {
                    public static LocalDate date(String text) { return LocalDate.parse(text.strip()); }
                    public static LocalDate date(Integer number) { return LocalDate.ofEpochDay(number); }
                    public static LocalDate logged(String text) { audit(); return LocalDate.parse(text); }
                }
                """, "Report.java", """
                import java.time.*;
                import java.util.*;
                class Report {
                    public void show(List<LocalDate> rows, String expiry, Integer epoch) {
                        rows.removeIf(date -> date.isAfter(Formats.date(expiry)));
                        rows.removeIf(date -> date.isAfter(Formats.date(epoch)));
                        rows.removeIf(date -> date.isAfter(Formats.logged(expiry)));
                    }
                }
                """);
        assertThat(RuleTests.checkProject(rule, sources)).extracting(Violation::line).containsExactly(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (String row : rows) { consume(row.trim()); }",
            "for (String row : rows) { consume(prefix.trim()); prefix = row; }",
            "for (String row : rows) { consume(this.mutable.toLowerCase()); }",
            "for (String row : rows) { consume(prefix.replace(row, \"\")); }",
            "for (String row : rows) { consume(prefix.trim()); break; }",
            "for (String row : List.of(\"a\", \"b\")) { consume(prefix.trim()); }",
            "rows.stream().map(row -> prefix.strip()).count();",
            "rows.stream().map(row -> prefix.strip()).findFirst();",
            "rows.stream().filter(row -> row.startsWith(prefix.toLowerCase()));",
            "rows.forEach(row -> consume(new java.math.BigDecimal(row)));",
            "rows.forEach(row -> consume(prefix.getBytes()));",
            "rows.forEach(row -> consume(row.toLowerCase()));",
            "rows.forEach(row -> consume(prefix.toLowerCase(Locale.forLanguageTag(row))));",
            "rows.forEach(row -> consume(read().strip()));"
    })
    public void avoidsChangingValuesArraysAndBoundedConsumption(String operation) {
        String code = """
                import java.util.*;
                class Report {
                    private String mutable;
                    public void process(List<String> rows, String prefix) {
                        %s
                    }
                }
                """.formatted(operation);
        assertThat(RuleTests.check(rule, code)).isEmpty();
    }

    @Test
    public void executionCountsUseTheActualInputOfEachTransform(@TempDir Path temp) throws Exception {
        Map<String, String> cases = new LinkedHashMap<>();
        for (String action : List.of(
                "for (String row : rows) { check(ARG, WORK); }",
                "rows.stream().filter(row -> check(ARG, WORK)).count();",
                "Predicate<String> test = row -> check(ARG, WORK); rows.stream().filter(test).count();",
                "rows.stream().map(row -> check(ARG, WORK)).findFirst();",
                "rows.stream().map(row -> check(ARG, WORK)).count();",
                "rows.stream().collect(Collectors.groupingBy(row -> check(ARG, WORK)));")) {
            for (String value : List.of("query", "row")) {
                for (String convert : List.of("Integer.parseInt(ARG.strip())", "ARG.toLowerCase(Locale.ROOT)",
                        "new BigDecimal(ARG.strip())")) {
                    String name = "Scan" + cases.size();
                    cases.put(name + ".java", probe(name, action.replace("WORK", convert).replace("ARG", value)));
                }
            }
        }
        List<String> differences = new ArrayList<>();
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, cases)) {
            for (Map.Entry<String, String> sample : cases.entrySet()) {
                String type = sample.getKey().replace(".java", "");
                int maximum = (int) compiled.loadClass(type).getMethod("execute").invoke(null);
                int hits = RuleTests.check(rule, sample.getValue()).size();
                if (hits != (maximum > 1 ? 1 : 0)) {
                    differences.add(type + " max calls per value=" + maximum + " hits=" + hits);
                }
            }
        }
        assertThat(differences).isEmpty();
    }

    public static String probe(String name, String operation) {
        return """
                import java.math.BigDecimal;
                import java.util.*;
                import java.util.stream.*;
                import java.util.function.*;
                public class %s {
                    private static final Map<String,Integer> calls = new HashMap<>();
                    public static boolean check(String value, Object result) {
                        calls.merge(value, 1, Integer::sum);
                        return result == null;
                    }
                    public static int execute() {
                        List<String> rows = IntStream.range(0, 40).mapToObj(Integer::toString).toList();
                        String query = " 72 ";
                        %s
                        return calls.values().stream().mapToInt(Integer::intValue).max().orElse(0);
                    }
                }
                """.formatted(name, operation);
    }

    @Test
    public void boundsEnumArraysAndEnumSetsFromTheDeclarationAcrossFiles() {
        Map<String, String> files = Map.of("Flag.java", """
                enum Flag {
                    ONE, TWO;
                    public void check(String search) {
                        for (Flag flag : values()) { show(search.trim()); }
                    }
                }
                """, "Convert.java", """
                import java.util.*;
                class Convert {
                    public void normalize(String input, Map<Integer, Flag> records) {
                        for (Flag flag : Flag.values()) { show(input.trim()); }
                        for (Flag flag : EnumSet.allOf(Flag.class)) { show(input.trim()); }
                        for (Flag flag : Flag.class.getEnumConstants()) { show(input.trim()); }
                        for (Flag flag : records.values()) { show(input.trim()); }
                    }
                }
                """);
        assertThat(RuleTests.checkProject(rule, files)).extracting(Violation::line).containsExactly(7);
    }

    @Test
    public void recognizesTestFrameworkAnnotationsWithoutSilencingNamesakes() {
        String body = """
                import java.util.*;
                class Example {
                    @TAG
                    public void probe(List<String> rows, String key) {
                        for (String row : rows) { consume(row.startsWith(key.trim())); }
                    }
                }
                """;
        for (String tag : List.of("com.code_intelligence.jazzer.junit.FuzzTest", "net.jqwik.api.Property",
                "com.pholser.junit.quickcheck.Property", "org.junit.experimental.theories.Theory")) {
            assertThat(RuleTests.check(rule, body.replace("TAG", tag))).isEmpty();
            String imported = "import " + tag + ";\n" + body.replace("TAG", tag.substring(tag.lastIndexOf('.') + 1));
            assertThat(RuleTests.check(rule, imported)).isEmpty();
        }
        assertThat(RuleTests.check(rule, body.replace("TAG", "domain.Property"))).hasSize(1);
    }
}
