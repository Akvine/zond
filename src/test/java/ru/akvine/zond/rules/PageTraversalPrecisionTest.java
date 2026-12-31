package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.AggregateRecomputedInLoopRule;
import ru.akvine.zond.rules.performance.FrequencyInLoopRule;
import ru.akvine.zond.rules.performance.IndexOfInLoopRule;
import ru.akvine.zond.rules.performance.ListContainsInLoopRule;
import ru.akvine.zond.rules.performance.StreamInLoopRule;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class PageTraversalPrecisionTest {
    private final StreamInLoopRule streams = new StreamInLoopRule();
    private final ListContainsInLoopRule membership = new ListContainsInLoopRule();

    @ParameterizedTest
    @ValueSource(strings = {"pos, end", "pos, Math.min(pos + width, rows.size())",
            "pos, Math.min(rows.size(), width + pos)"})
    public void oneDisjointTraversalIsNotARepeatedSearch(String bounds) {
        String code = """
                import java.util.*;
                class Batch {
                    public static boolean find(List<String> rows, String key) {
                        return rows.contains(key);
                    }
                    public static void run(List<String> rows, int width, String key) {
                        for (int pos = 0; pos < rows.size(); pos += width) {
                            int end = Math.min(pos + width, rows.size());
                            List<String> page = rows.subList(%s);
                            List<String> alias = page;
                            consume(page.stream().anyMatch(key::equals));
                            consume(find(alias, key));
                            consume(page.indexOf(key));
                            consume(Collections.frequency(alias, key));
                            consume(Collections.max(rows.subList(%s)));
                        }
                    }
                }
                """.formatted(bounds, bounds);
        for (Rule rule : List.of(streams, membership, new IndexOfInLoopRule(), new FrequencyInLoopRule(),
                new AggregateRecomputedInLoopRule())) {
            assertThat(RuleTests.lines(rule, code)).as(rule.code()).isEmpty();
        }
    }

    @Test
    public void constantStrideAndFinalPartialPageCoverExactlyTheInput() {
        List<Integer> data = IntStream.range(0, 157).boxed().toList();
        AtomicInteger seen = new AtomicInteger();
        for (int start = 0; start < data.size(); start += 25) {
            int end = Math.min(start + 25, data.size());
            data.subList(start, end).forEach(item -> seen.incrementAndGet());
        }
        assertThat(seen).hasValue(data.size());
        String code = """
                import java.util.*;
                class Console {
                    public static final int PAGE_SIZE = 25;
                    public void browse(List<Long> rows, long[] ids, long key) {
                        for (int start = 0; start < rows.size(); start += PAGE_SIZE) {
                            int end = Math.min(start + PAGE_SIZE, rows.size());
                            List<Long> page = rows.subList(start, end);
                            consume(page.stream().filter(value -> value == key).findFirst());
                            consume(Arrays.stream(ids, start, end).sum());
                            consume(rows.subList(0, end).stream().anyMatch(value -> value == key));
                            consume(rows.subList(start, rows.size()).stream().toList());
                            consume(Arrays.stream(ids, 0, end).sum());
                            for (Long other : rows) {
                                consume(page.stream().anyMatch(other::equals));
                            }
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(streams, code)).containsExactly(10, 11, 12, 14);
    }

    @Test
    public void overlappingWindowsOrModifiedIndexDoNotProveAOneTimeVisit() {
        String code = """
                import java.util.*;
                class Batch {
                    public void run(List<Integer> rows, int width) {
                        for (int start = 0; start < rows.size(); start += 32) {
                            use(rows.subList(start, Math.min(start + 64, rows.size())).contains(5));
                        }
                        for (int start = 0; start < rows.size(); start += width) {
                            use(rows.subList(start, Math.min(start + width, rows.size())).contains(4));
                            start -= adjust();
                        }
                        for (Integer key : rows) {
                            for (int offset = 0; offset < rows.size(); offset += width) {
                                use(rows.subList(offset, Math.min(offset + width, rows.size())).contains(key));
                            }
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(membership, code)).containsExactly(5, 8, 13);
    }

    @Test
    public void extraStatementsBeforeAnExitAreNotAdditionalIterations() {
        String code = """
                import java.util.*;
                class Batch {
                    public void run(List<String> rows, List<String> values) {
                        for (String row : rows) {
                            if (valid(row)) {
                                boolean found = values.contains(row);
                                report(row, found);
                                return;
                            }
                            if (other(row)) {
                                boolean found = values.contains(row);
                                report(row, found);
                                break;
                            }
                            boolean found = values.contains(row);
                            if (found) {
                                continue;
                            }
                            return;
                        }
                        rows.forEach(row -> {
                            boolean found = values.contains(row);
                            report(row, found);
                            return;
                        });
                    }
                }
                """;
        assertThat(RuleTests.lines(membership, code)).containsExactly(15, 22);
    }
}
