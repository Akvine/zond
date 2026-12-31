package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.MismatchedSelectionRule;

import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

public class MismatchedSelectionPrecisionTest {
    private final MismatchedSelectionRule rule = new MismatchedSelectionRule();

    @Test
    public void preservesTheNonemptyBranchWhenAFallbackCanReplaceTheSubset() {
        String source = """
                import java.util.*;
                import java.util.stream.Collectors;
                import java.security.SecureRandom;
                class LoadBalancer {
                    private final SecureRandom rng = new SecureRandom();
                    public void build(List<List<Server>> pools) {
                        pools.forEach(instances -> {
                            List<Server> available;
                            available = instances.stream().filter(Server::ready).collect(Collectors.toList());
                            if (available.isEmpty()) {
                                available = instances;
                            }
                            int index = rng.nextInt(available.size());
                            send(instances.get(index));
                        });
                    }
                }
                """;
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("исключённый");
            assertThat(issue.steps()).extracting(Violation.Step::line).containsExactly(9, 13, 14);
        });
        assertThat(RuleTests.check(rule, source.replace("instances.get(index)", "available.get(index)"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "List<Integer> selected = all.stream().filter(i -> i > 0).toList();",
            "List<Integer> selected = new ArrayList<>(all); selected.removeIf(i -> i <= 0);",
            "List<Integer> selected = all.stream().skip(2).toList();",
            "List<Integer> selected = all.subList(1, all.size());",
            "List<Integer> selected = all.stream().dropWhile(i -> i < 2).toList();",
            "List<Integer> selected = all.stream().distinct().toList();",
            "List<Integer> selected = List.copyOf(all.stream().filter(i -> i > 0).toList());"
    })
    public void tracksTheIndexThroughAssignmentsInBothDirections(String selection) {
        String code = """
                import java.util.*;
                class Selector {
                    public void select(List<Integer> all, Random rng) {
                        %s
                        int bound = selected.size();
                        int choice = rng.nextInt(bound);
                        send(all.get(choice));
                        send(selected.get(all.size() - 1));
                        send(selected.get(choice));
                        send(all.get((int) (Math.random() * selected.size())));
                    }
                }
                """.formatted(selection);
        assertThat(RuleTests.lines(rule, code)).containsExactly(7, 8, 10);
    }

    @Test
    public void rejectsArbitraryBoundsSameListPrefixesAndResetValues() {
        String code = """
                import java.util.*;
                class Selector {
                    public void select(List<Integer> all, Random random, List<Integer> independent) {
                        List<Integer> copy = new ArrayList<>(all);
                        List<Integer> prefix = all.subList(0, 3);
                        List<Integer> selected = all.stream().filter(i -> i > 0).toList();
                        List<Integer> alias = selected;
                        send(selected.get(random.nextInt(alias.size())));
                        send(all.get(random.nextInt(prefix.size())));
                        send(all.get(random.nextInt(independent.size())));
                        send(all.get(random.nextInt(copy.size())));
                        selected = all;
                        send(all.get(random.nextInt(selected.size())));
                    }
                }
                """;
        assertThat(RuleTests.check(rule, code)).isEmpty();
    }

    @Test
    public void validBoundsCanStillPickARejectedRow() {
        List<Integer> all = List.of(-1, -2, 1, 2);
        List<Integer> available = all.stream().filter(value -> value > 0).toList();
        int index = new Random(23).nextInt(available.size());
        assertThat(all.get(index)).isNegative();
        assertThat(available.get(index)).isPositive();
    }
}
