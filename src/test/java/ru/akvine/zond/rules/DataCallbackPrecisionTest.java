package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class DataCallbackPrecisionTest {
    public static List<String> operations() {
        return List.of(
                "items.sort(Comparator.comparingInt(ACTION));",
                "Collections.sort(items, Comparator.comparingInt(ACTION));",
                "Collections.max(items, Comparator.comparingInt(ACTION));",
                "Arrays.sort(items.toArray(Integer[]::new), Comparator.comparingInt(ACTION));",
                "items.stream().sorted(Comparator.comparingInt(ACTION)).toList();",
                "items.stream().sorted(Comparator.comparingInt(ACTION)).count();",
                "items.stream().sorted(Comparator.comparingInt(ACTION));",
                "items.stream().min(Comparator.comparingInt(ACTION));",
                "items.stream().limit(1).max(Comparator.comparingInt(ACTION));",
                "Comparator<Integer> by = Comparator.comparingInt(ACTION); items.sort(by.reversed());",
                "Comparator<Integer> unused = Comparator.comparingInt(ACTION);",
                "items.stream().collect(Collectors.groupingBy(ACTION));",
                "items.stream().collect(Collectors.summingInt(ACTION));",
                "items.stream().collect(Collectors.toMap(i -> i, ACTION));",
                "items.stream().collect(Collectors.collectingAndThen(Collectors.groupingBy(ACTION), Map::size));",
                "items.stream().collect(Collectors.groupingBy(i -> i, Collectors.summingInt(ACTION)));",
                "items.stream().limit(1).collect(Collectors.groupingBy(i -> i, Collectors.summingInt(ACTION)));",
                "Collector<Integer,?,Map<Integer,List<Integer>>> unused = Collectors.groupingBy(ACTION);",
                "Collector<Integer,?,Map<Integer,List<Integer>>> c = Collectors.groupingBy(ACTION); items.stream().collect(c);",
                "java.util.function.Function<Integer,Integer> f = ACTION; items.stream().map(f).toList();",
                "java.util.function.Function<Integer,Integer> f = ACTION; items.stream().map(f).count();",
                "java.util.function.Function<Integer,Integer> f = ACTION; items.stream().map(f).findFirst();",
                "items.stream().map(ACTION).limit(1).toList();",
                "items.stream().map(ACTION).filter(i -> i == 5).limit(1).toList();",
                "items.stream().map(ACTION).skip(3).limit(1).toList();",
                "items.stream().map(ACTION).sorted().limit(1).toList();",
                "items.stream().map(ACTION).limit(1).filter(i -> i == 5).toList();",
                "items.stream().map(ACTION).limit(1).sorted().toList();"
        );
    }

    @Test
    public void verifiesTheNumberOfActualGatewayInvocations(@TempDir Path temp) throws Exception {
        Map<String, String> examples = new LinkedHashMap<>();
        for (boolean database : List.of(true, false)) {
            for (String operation : operations()) {
                for (String action : List.of("gateway::save", "(Integer i) -> gateway.save(i)")) {
                    String name = (database ? "Database" : "Remote") + examples.size();
                    String source = StreamDemandPrecisionTest.program(name, database, operation.replace("ACTION", action))
                            .replace("List.of(1,2,3,4,5)", "new ArrayList<>(List.of(1,2,3,4,5))");
                    examples.put("probes/" + name + ".java", source);
                }
            }
        }
        assertInvocations(temp, examples);
    }

    public static void assertInvocations(Path temp, Map<String, String> examples) throws Exception {
        List<String> differences = new ArrayList<>();
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, examples)) {
            for (Map.Entry<String, String> example : examples.entrySet()) {
                String type = example.getKey().replace(".java", "").replace('/', '.');
                int calls = (int) compiled.loadClass(type).getMethod("run").invoke(null);
                Rule rule = type.contains("Database") ? new RepositoryCallInLoopRule() : new HttpCallInLoopRule();
                int findings = RuleTests.check(rule, example.getValue()).size();
                if (findings != (calls > 1 ? 1 : 0)) {
                    String body = example.getValue().lines().filter(line -> line.contains("gateway.") || line.contains("gateway::"))
                            .findFirst().orElse("");
                    differences.add(type + " calls=" + calls + " findings=" + findings + " " + body.trim());
                }
            }
        }
        assertThat(differences).isEmpty();
    }

    @Test
    public void mentionsTheRepeatedKeyInsteadOfProposingAPageForEveryComparison() {
        for (boolean database : List.of(true, false)) {
            Rule rule = database ? new RepositoryCallInLoopRule() : new HttpCallInLoopRule();
            String source = StreamDemandPrecisionTest.program("Order", database,
                    "items.sort(Comparator.comparingInt(gateway::save));");
            assertThat(RuleTests.check(rule, source)).singleElement().satisfies(finding ->
                    assertThat(finding.message()).contains("O(N log N)", "до сортировки"));
        }
    }

    @Test
    public void distinguishesACollectorFinisherAndAMapSupplierFromPerRowOperations() {
        String source = StreamDemandPrecisionTest.program("Order", true, """
                items.stream().collect(Collectors.collectingAndThen(Collectors.toList(), all -> gateway.save(all.size())));
                items.stream().collect(Collectors.groupingBy(i -> i, () -> {
                    gateway.save(0);
                    return new HashMap<>();
                }, Collectors.toList()));
                """);
        assertThat(RuleTests.check(new RepositoryCallInLoopRule(), source)).isEmpty();
    }
}
