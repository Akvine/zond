package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.BulkOperationWithListRule;
import ru.akvine.zond.rules.performance.ListContainsInLoopRule;
import ru.akvine.zond.rules.performance.TopKSortRule;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class BulkSearchPrecisionTest {
    private final BulkOperationWithListRule bulk = new BulkOperationWithListRule();
    private final ListContainsInLoopRule membership = new ListContainsInLoopRule();

    @Test
    public void distinguishesSetImplementationsAndFollowsBothSidesThroughViews() {
        String source = """
                import java.util.*;
                import java.util.concurrent.*;
                class Catalog {
                    public void reconcile(List<String> users, List<String> denied, Set<String> indexed, String[] raw) {
                        Collection<String> line = new ArrayList<>(denied);
                        Collection<String> keys = new HashSet<>(denied);
                        Set<String> compared = new CopyOnWriteArraySet<>(denied);
                        users.removeAll(line);
                        users.retainAll(Collections.unmodifiableList(denied));
                        Collections.disjoint(line, users);
                        Collections.disjoint(users, keys);
                        Collections.disjoint(compared, indexed);
                        Collections.disjoint(indexed, compared);
                        users.removeAll(Arrays.asList(raw));
                        users.removeAll(keys);
                        indexed.containsAll(denied);
                        users.containsAll(denied.subList(1, 4));
                        users.removeAll(new ArrayList<>(List.of("fixed")));
                        new ArrayList<>(List.of("fixed")).removeAll(line);
                    }
                }
                """;
        assertThat(RuleTests.lines(bulk, source)).containsExactly(8, 9, 10, 12, 14);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (data.size() <= 10) { WORK }",
            "if (20 > probes.size()) { WORK }",
            "if (data.size() > 5) { return; } WORK",
            "int count = data.size(); if (count <= 10) { WORK }",
            "boolean small = probes.size() < 5; if (small) { WORK }",
            "if (data.size() > 4) { other(); } else { WORK }",
            "List<String> same = probes; if (same.size() <= 2) { WORK }",
            "if (data.isEmpty()) { WORK }",
            "if (ready && probes.size() <= 20) { WORK }"
    })
    public void takesARealLimitOnEitherSideIntoAccount(String body) {
        assertThat(RuleTests.check(bulk, program(body, "data.containsAll(probes);"))).isEmpty();
        assertThat(RuleTests.check(membership, program(body, "probes.stream().filter(data::contains).toList();")))
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (probes.size() > 20) { WORK }",
            "if (data.size() <= 21) { WORK }",
            "if (ready || probes.size() <= 2) { WORK }",
            "assert data.size() < 4; WORK",
            "if (data.size() <= 10) { data.addAll(extra); WORK }",
            "int size = data.size(); data.addAll(extra); if (size <= 10) { WORK }",
            "if (probes.size() <= 4) { populate(probes); WORK }",
            "if (extra.isEmpty()) { WORK }"
    })
    public void retainsWarningsForUnrelatedStaleOrOptionalLimits(String body) {
        assertThat(RuleTests.check(bulk, program(body, "data.containsAll(probes);"))).hasSize(1);
        assertThat(RuleTests.check(membership, program(body, "probes.stream().filter(data::contains).toList();")))
                .hasSize(1);
    }

    public static String program(String body, String operation) {
        return """
                import java.util.*;
                class Catalog {
                    public void update(List<String> data, List<String> probes, List<String> extra, boolean ready) {
                        %s
                    }
                }
                """.formatted(body.replace("WORK", operation));
    }

    @Test
    public void recordsBothAnEarlyMissAndTheQuadraticPathForTheSameOperation() {
        AtomicInteger comparisons = new AtomicInteger();
        List<MembershipPrecisionTest.Key> left = IntStream.range(0, 128)
                .mapToObj(index -> new MembershipPrecisionTest.Key(index, comparisons)).toList();
        List<MembershipPrecisionTest.Key> right = new ArrayList<>(left);
        Collections.reverse(right);
        comparisons.set(0);
        assertThat(left.containsAll(right)).isTrue();
        int allPresent = comparisons.get();
        right.addFirst(new MembershipPrecisionTest.Key(-1, comparisons));
        comparisons.set(0);
        assertThat(left.containsAll(right)).isFalse();
        assertThat(allPresent).isGreaterThan(32 * comparisons.get());
    }

    @Test
    public void usesTheOrderOfAnUnderlyingTreeMapOnlyWhenTheRecordKeyMatches() {
        String source = """
                import java.util.*;
                class Timeline {
                    public record Row(int day, int count) {}
                    public Map<Integer,Row> rows(Map<Integer,Integer> counts) {
                        Map<Integer,Row> result = new TreeMap<>();
                        counts.forEach((day, value) -> result.put(day, new Row(day, value)));
                        return result;
                    }
                    public void recent(Map<Integer,Integer> counts) {
                        Map<Integer,Row> all = rows(counts);
                        all.values().stream().sorted(Comparator.comparing(Row::day).reversed()).limit(14).toList();
                        all.values().stream().sorted(Comparator.comparing(Row::count).reversed()).limit(14).toList();
                    }
                }
                """;
        TopKSortRule top = new TopKSortRule();
        assertThat(RuleTests.check(top, source)).hasSize(2).satisfies(issues -> {
            assertThat(issues.getFirst().message()).contains("descendingMap().values()");
            assertThat(issues.getLast().message()).doesNotContain("descendingMap()");
        });
        String custom = source.replace("new TreeMap<>()", "new TreeMap<>(Comparator.reverseOrder())");
        assertThat(RuleTests.check(top, custom)).hasSize(2)
                .allSatisfy(issue -> assertThat(issue.message()).doesNotContain("descendingMap()"));
    }
}
