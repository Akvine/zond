package ru.akvine.zond.rules;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import tools.jackson.databind.ObjectMapper;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class NetworkBatchPrecisionTest {
    private static final String PROGRAM = """
            package probes;
            import java.util.*;
            import java.util.stream.Collectors;
            import tools.jackson.databind.ObjectMapper;
            import com.google.gson.Gson;
            public class %s {
                public @interface RequestHeader {}
                public @interface RequestBody {}
                public @interface FeignClient {}
                @FeignClient public interface Transport {
                    void submit(@RequestHeader Object header, @RequestBody Object payload);
                }
                public static ObjectMapper mapper = new ObjectMapper();
                public static Gson gson = new Gson();
                public static Transport remote;
                public static boolean run() {
                    List<Object> sent = new ArrayList<>();
                    remote = (header, payload) -> sent.add(payload);
                    load(List.of(1,2,3,4,5,6));
                    if (sent.size() != 2) {
                        throw new IllegalStateException();
                    }
                    return sent.stream().allMatch(body -> List.of("[1,2,3]", "[4,5,6]", "[2,4,6]", "[1,3,5]")
                            .contains(String.valueOf(body).replace(" ", "")));
                }
                public static void load(List<Integer> all) {
                    %s
                }
                public static void relay(List<Integer> values) {
                    send(List.copyOf(values));
                }
                public static void send(List<Integer> rows) {
                    %s
                }
            }
            """;

    public static void sample(Map<String, String> samples, boolean grouped, String action) {
        String slice = """
                for (int i = 0; i < all.size(); i += 3) {
                    List<Integer> rows = all.subList(i, Math.min(i + 3, all.size()));
                    %s
                }
                """;
        String bins = """
                Map<Integer,List<Integer>> bins = all.stream().collect(Collectors.groupingBy(i -> i %% 2,
                        Collectors.mapping(i -> i, Collectors.toList())));
                bins.forEach((key, rows) -> { %s });
                """;
        for (String invocation : List.of(action, "send(rows);", "relay(rows);")) {
            String name = "NetworkBatch" + samples.size();
            samples.put("probes/" + name + ".java", PROGRAM.formatted(name,
                    (grouped ? bins : slice).formatted(invocation), action));
        }
    }

    @Test
    public void requestBodyControlsBatchEvidence(@TempDir Path temp) throws Exception {
        for (boolean grouped : List.of(false, true)) {
            Map<String, String> samples = new LinkedHashMap<>();
            for (String item : List.of("rows", "rows.get(0)", "List.copyOf(rows)", "List.of(rows.get(0))")) {
                sample(samples, grouped, "remote.submit(rows, " + item + ");");
                sample(samples, grouped, "remote.submit(rows, mapper.writeValueAsString(" + item + "));");
                sample(samples, grouped, "String encoded = gson.toJson(" + item + "); remote.submit(rows, encoded);");
            }
            compare(temp.resolve(grouped ? "groups" : "slices"), grouped, samples);
        }
    }

    public static void compare(Path temp, boolean grouped, Map<String, String> samples) throws Exception {
        List<String> errors = new ArrayList<>();
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, samples, ObjectMapper.class, Gson.class,
                tools.jackson.core.json.JsonFactory.class, com.fasterxml.jackson.annotation.JsonValue.class)) {
            for (Map.Entry<String, String> sample : samples.entrySet()) {
                String type = sample.getKey().replace(".java", "").replace('/', '.');
                boolean complete = (boolean) compiled.loadClass(type).getMethod("run").invoke(null);
                List<Violation> issues = RuleTests.check(new HttpCallInLoopRule(), sample.getValue());
                if (issues.size() != (complete && !grouped ? 0 : 1)
                        || !issues.isEmpty() && (issues.getFirst().confidence() == Confidence.SUSPICION) != complete) {
                    errors.add(type + " grouped=" + grouped + " complete=" + complete);
                }
            }
        }
        assertThat(errors).isEmpty();
    }

    @Test
    public void methodReferencesDoNotExemptWrappersThatSendOnlyOneItem() {
        String code = """
                import java.util.*;
                import com.google.common.collect.Lists;
                public class Sender {
                    private RestTemplate rest;
                    public void load(List<Integer> rows) {
                        Lists.partition(rows, 20).forEach(this::whole);
                        Lists.partition(rows, 20).forEach(this::first);
                        Lists.partition(rows, 20).forEach(this::both);
                    }
                    public void whole(List<Integer> rows) { rest.postForEntity("/bulk", rows, String.class); }
                    public void first(List<Integer> rows) { rest.postForEntity("/item", rows.get(0), String.class); }
                    public void both(List<Integer> rows) { whole(rows); first(rows); }
                }
                """;
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), code)).containsExactly(7, 8);
    }

    @Test
    public void groupRequestsStayVisibleAndAnIndividualCallTakesPriority() {
        String code = """
                import java.util.*;
                import java.util.stream.Collectors;
                public class Sender {
                    private RestTemplate rest;
                    public void load(List<Integer> rows) {
                        Map<Integer,List<Integer>> bins = split(rows);
                        for (Map.Entry<Integer,List<Integer>> entry : bins.entrySet()) {
                            send(entry.getKey(), entry.getValue());
                        }
                        bins.values().forEach(this::both);
                    }
                    public Map<Integer,List<Integer>> split(List<Integer> rows) {
                        return rows.stream().collect(Collectors.groupingBy(value -> value % 10));
                    }
                    public void send(int key, List<Integer> rows) { rest.postForEntity("/bulk", rows, String.class); }
                    public void both(List<Integer> rows) {
                        rest.postForEntity("/bulk", rows, String.class);
                        rest.getForObject("/single", String.class, rows.get(0));
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new HttpCallInLoopRule(), code);
        assertThat(findings).hasSize(2);
        assertThat(findings).filteredOn(issue -> issue.line() == 8).singleElement().satisfies(issue -> {
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(issue.message()).contains("групп");
        });
        assertThat(findings).filteredOn(issue -> issue.line() == 10).singleElement().satisfies(issue -> {
            assertThat(issue.confidence()).isNotEqualTo(Confidence.SUSPICION);
            assertThat(issue.message()).contains("getForObject");
        });
    }

    @Test
    public void httpEntityReadsACollectionAtSendTimeAndJsonAtSerializationTime() {
        String code = """
                import java.util.*;
                import org.springframework.http.HttpEntity;
                import com.google.common.collect.Lists;
                import io.jmix.core.EntitySerialization;
                public class Sender {
                    private RestTemplate rest;
                    private EntitySerialization serializer;
                    public void load(List<Integer> all) {
                        for (List<Integer> rows : Lists.partition(all, 8)) {
                            HttpEntity<?> request = new HttpEntity<>(%s, headers());
                            rows.remove(0);
                            rest.exchange("/bulk", HttpMethod.POST, request, String.class);
                        }
                    }
                }
                """;
        HttpCallInLoopRule rule = new HttpCallInLoopRule();
        assertThat(RuleTests.lines(rule, code.formatted("serializer.objectToJson(rows)"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.formatted("List.copyOf(rows)"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.formatted("rows"))).containsExactly(12);
        assertThat(RuleTests.lines(rule, code.formatted("serializer.objectToJson(rows.get(0))"))).containsExactly(12);
        assertThat(RuleTests.lines(rule, code.formatted("serializer.objectToJson(rows)")
                .replace("io.jmix.core", "project.format"))).containsExactly(12);
        assertThat(RuleTests.lines(rule, code.formatted("rows").replace("rows.remove(0);", ""))).isEmpty();
    }
}
