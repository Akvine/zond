package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.codesmell.SizeComparedToZeroRule;
import ru.akvine.zond.rules.performance.QueueSizeInLoopRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class QueueSizePrecisionTest {
    private final QueueSizeInLoopRule queue = new QueueSizeInLoopRule();

    @ParameterizedTest
    @ValueSource(strings = {"ConcurrentLinkedQueue", "ConcurrentLinkedDeque", "LinkedTransferQueue"})
    public void onlyRepeatedCallsOnLinkedConcurrentQueuesAreLinear(String type) {
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                class Batch {
                    public void run(List<Integer> data) {
                        Queue<Integer> original = new %s<>(data);
                        Queue<Integer> items = original;
                        for (int i = 0; i < items.size(); i++) {
                            report(i);
                        }
                        int n = items.size();
                        for (int i = 0; i < n; i++) {
                            report(i);
                        }
                        report(data.stream().mapToInt(i -> items.size()).sum());
                        report(data.stream().map(i -> items.size()).count());
                        report(data.stream().mapToInt(i -> items.size()).findFirst());
                        Collection<Integer> view = Collections.unmodifiableCollection(new %s<>(data));
                        for (Integer item : data) {
                            report(view.size());
                        }
                    }
                }
                """.formatted(type, type);
        assertThat(RuleTests.lines(queue, code)).containsExactly(7, 14, 19);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ArrayDeque", "LinkedList", "LinkedBlockingDeque", "LinkedBlockingQueue", "PriorityQueue"})
    public void queueNameDoesNotImplyLinearSize(String type) {
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                class Batch {
                    public void run(List<Integer> data, ConcurrentLinkedQueue<Integer> other) {
                        Queue<Integer> queue = new %s<>(data);
                        for (Integer item : data) {
                            report(queue.size());
                        }
                    }
                }
                """.formatted(type);
        assertThat(RuleTests.check(queue, code)).isEmpty();
    }

    @Test
    public void confirmsImplementationThroughTheCallerAndMethodWithTheLoop() {
        String aggregate = """
                import java.util.*;
                public class Stats {
                    public static int read(Queue<String> rows) {
                        return rows.size();
                    }
                    public static int total(Queue<String> rows, List<String> keys) {
                        int n = 0;
                        for (String key : keys) {
                            n += read(rows);
                        }
                        return n;
                    }
                }
                """;
        String caller = """
                import java.util.*;
                import java.util.concurrent.*;
                public class Report {
                    public int count(List<String> rows) {
                        return Stats.total(new %s<>(rows), rows);
                    }
                }
                """;
        String forwarded = caller.replace("return Stats.total(new %s<>(rows), rows);",
                "Queue<String> items = new %s<>(rows); return Stats.total(items, rows);");
        assertThat(RuleTests.checkProject(queue, Map.of("Stats.java", aggregate,
                "Report.java", forwarded.formatted("ConcurrentLinkedQueue")))).hasSize(1);
        assertThat(RuleTests.checkProject(queue, Map.of("Stats.java", aggregate,
                "Report.java", forwarded.formatted("LinkedBlockingQueue")))).isEmpty();
        assertThat(RuleTests.checkProject(queue, Map.of("Stats.java", aggregate,
                "Report.java", caller.formatted("ConcurrentLinkedQueue")))).hasSize(1);
        assertThat(RuleTests.checkProject(queue, Map.of("Stats.java", aggregate,
                "Report.java", caller.formatted("ArrayDeque")))).isEmpty();
        assertThat(RuleTests.checkProject(queue, Map.of("Stats.java", aggregate))).isEmpty();
    }

    @Test
    public void pollingLoopHasOneActionableMessageAndPlainEmptinessTestStillHasTheStyleAdvice() {
        String code = """
                import java.util.concurrent.*;
                class Worker {
                    public void run(ConcurrentLinkedQueue<String> queue) {
                        if (queue.size() == 0) {
                            return;
                        }
                        while (queue.size() > 0) {
                            consume(queue.poll());
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(queue, code)).containsExactly(7);
        assertThat(RuleTests.lines(new SizeComparedToZeroRule(), code)).containsExactly(4);
    }

    @Test
    public void unrelatedQueueAndShortListsDoNotInheritTheExpensiveContract() {
        String code = """
                import java.util.*;
                class ConcurrentLinkedQueue<T> {
                    public int size() {
                        return 1;
                    }
                }
                class Worker {
                    public void run(List<Integer> data, ConcurrentLinkedQueue<Integer> other) {
                        Queue<String> tiny = new java.util.concurrent.ConcurrentLinkedQueue<>(List.of("item"));
                        Queue<Integer> few = new java.util.concurrent.ConcurrentLinkedQueue<>(Arrays.asList(1));
                        for (Integer item : data) {
                            consume(few.size());
                            consume(tiny.size());
                            consume(other.size());
                        }
                    }
                }
                """;
        assertThat(RuleTests.check(queue, code)).isEmpty();
    }
}
