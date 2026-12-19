package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.CircularDependencyRule;
import ru.akvine.zond.rules.support.OrderedCycles;

public class SpringDependencyGraphPrecisionTest {
    @Test
    public void preservesTheFirstOrderedPathForEveryThreeVertexGraph() {
        List<String> vertices = List.of("A", "B", "C");
        for (int mask = 0; mask < 512; mask++) {
            Map<String, Set<String>> edges = new HashMap<>();
            int bit = 1;
            for (String from : vertices) {
                Set<String> targets = new TreeSet<>();
                for (String to : vertices) {
                    if ((mask & bit) != 0) {
                        targets.add(to);
                    }
                    bit <<= 1;
                }
                edges.put(from, targets);
            }
            OrderedCycles cycles = new OrderedCycles(edges);
            for (String start : vertices) {
                List<String> path = new ArrayList<>(List.of(start));
                boolean found = search(edges, path, new HashSet<>());
                assertThat(cycles.firstFrom(start)).as("graph %s, start %s", mask, start)
                        .isEqualTo(found ? path : List.of());
            }
        }
    }

    // Эталонный поиск без предварительного разбиения на компоненты для малых графов.
    private boolean search(Map<String, Set<String>> edges, List<String> path, Set<String> visited) {
        String start = path.getFirst();
        for (String next : edges.get(path.getLast())) {
            if (next.equals(start)) {
                return true;
            }
            if (start.compareTo(next) < 0 && visited.add(next)) {
                path.add(next);
                if (search(edges, path, visited)) {
                    return true;
                }
                path.removeLast();
            }
        }
        return false;
    }

    @Test
    public void deepAcyclicChainAndRingDoNotRequireRecursion() {
        int count = 20_000;
        Map<String, Set<String>> edges = new HashMap<>();
        for (int i = 0; i < count; i++) {
            edges.put(Integer.toString(count + i), Set.of(Integer.toString(count + i + 1)));
        }
        String start = Integer.toString(count);
        String end = Integer.toString(2 * count);
        OrderedCycles chain = new OrderedCycles(edges);
        assertThat(edges.keySet().stream().allMatch(key -> chain.firstFrom(key).isEmpty())).isTrue();
        edges.put(end, Set.of(start));
        OrderedCycles ring = new OrderedCycles(edges);
        assertThat(ring.firstFrom(start)).hasSize(count + 1).startsWith(start).endsWith(end);
        assertThat(ring.firstFrom(end)).isEmpty();
    }

    @Test
    public void ambiguousExternalInterfaceDoesNotBindToAnArbitraryImplementation() {
        Map<String, String> files = new HashMap<>();
        files.put("A.java", "@Service class A { A(ExternalClient client) {} }");
        files.put("B.java", "@Service class B implements ExternalClient { B(A a) {} }");
        List<Violation> one = RuleTests.checkProject(new CircularDependencyRule(), files);
        assertThat(one).singleElement().satisfies(finding -> assertThat(finding.message()).contains("A -> B -> A"));
        files.put("C.java", "@Service class C implements ExternalClient { C(A a) {} }");
        assertThat(RuleTests.checkProject(new CircularDependencyRule(), files)).isEmpty();
    }

    @Test
    public void ignoresAcyclicTailAndReportsTwoOverlappingCyclesInOrder() {
        Map<String, String> files = Map.of(
                "A.java", "@Service class A { A(B b) {} }",
                "B.java", "@Service class B { B(A a, C c, D d) {} }",
                "C.java", "@Service class C { C(B b) {} }",
                "D.java", "@Service class D { D(@Lazy A deferred) {} }");
        assertThat(RuleTests.checkProject(new CircularDependencyRule(), files)).satisfiesExactly(
                first -> assertThat(first.message()).contains("A -> B -> A"),
                second -> assertThat(second.message()).contains("B -> C -> B"));
    }
}
