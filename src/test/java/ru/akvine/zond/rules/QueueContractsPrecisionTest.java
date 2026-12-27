package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.EmptyQueueReadRule;
import ru.akvine.zond.rules.logical.EmptyStackReadRule;
import ru.akvine.zond.rules.logical.MovingQueueSizeRule;
import ru.akvine.zond.rules.logical.NonComparableQueueItemRule;
import ru.akvine.zond.rules.logical.NullQueueElementRule;
import ru.akvine.zond.rules.logical.PriorityQueueTraversalRule;
import ru.akvine.zond.rules.logical.QueueCapacityExceededRule;
import ru.akvine.zond.rules.logical.SharedMutableFillRule;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.EmptyStackException;
import java.util.LinkedList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Stack;
import java.util.concurrent.ArrayBlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class QueueContractsPrecisionTest {
    private static String sample(String operations) {
        return """
                import java.util.*;
                import java.util.concurrent.*;
                class Batch {
                    public void drain() throws InterruptedException {
                        %s
                    }
                }
                """.formatted(operations);
    }

    @Test
    public void jdkSeparatesNullSentinelsRequiredOperationsAndBoundedInsertion() {
        Deque<Integer> deque = new ArrayDeque<>();
        assertThat(deque.poll()).isNull();
        assertThatThrownBy(deque::pop).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> deque.add(null)).isInstanceOf(NullPointerException.class);
        Deque<Integer> list = new LinkedList<>();
        list.add(null);
        assertThat(list.remove()).isNull();
        assertThatThrownBy(new Stack<>()::peek).isInstanceOf(EmptyStackException.class);
        ArrayBlockingQueue<Integer> queue = new ArrayBlockingQueue<>(2);
        assertThatThrownBy(() -> queue.addAll(List.of(1, 2, 3))).isInstanceOf(IllegalStateException.class);
        assertThat(queue).containsExactly(1, 2);
        assertThat(queue.offer(4)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ArrayDeque", "ConcurrentLinkedDeque", "LinkedBlockingDeque"})
    public void usesConcreteContractBehindDequeAlias(String type) {
        NullQueueElementRule rule = new NullQueueElementRule();
        String code = sample("""
                Deque<String> tasks = new %s<>();
                Queue<String> delegate = tasks;
                String task = null;
                delegate.offer(task);
                """.formatted(type));
        assertThat(RuleTests.lines(rule, code)).containsExactly(8);
        assertThat(RuleTests.lines(rule, code.replace(type, "LinkedList"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("task = null", "task = \"run\""))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"LinkedList", "ArrayDeque", "ConcurrentLinkedDeque", "LinkedBlockingDeque"})
    public void tracksRemovalAcrossAliasesAndConstructorCopies(String type) {
        String start = "Deque<String> q = new " + type + "<>(List.of(\"job\")); Deque<String> alias = q; ";
        EmptyQueueReadRule rule = new EmptyQueueReadRule();
        assertThat(RuleTests.lines(rule, sample(start + "q.removeLast(); alias.pop();"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, sample(start + "q.getLast(); alias.pop();"))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(start + "q.clear(); if (!alias.isEmpty()) { q.pop(); }"))).isEmpty();
        AlwaysNullDereferenceRule nullable = new AlwaysNullDereferenceRule();
        assertThat(RuleTests.lines(nullable, sample(start + "q.poll(); alias.peek().isEmpty();"))).containsExactly(5);
        assertThat(RuleTests.lines(nullable, sample(start + "alias.peek().isEmpty();"))).isEmpty();
        String guarded = start + "q.clear(); String value = alias.peek(); if (value != null) { value.length(); }";
        assertThat(RuleTests.lines(nullable, sample(guarded))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"pop", "peek"})
    public void stackPeekThrowsAndPushStoresTheLastItem(String read) {
        String code = sample("Stack<String> q = new Stack<>(); q.push(null); q.pop(); q." + read + "();");
        EmptyStackReadRule rule = new EmptyStackReadRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(5);
        assertThat(RuleTests.lines(rule, code.replace("q.pop(); ", ""))).isEmpty();
        String handled = sample("Stack<Long> q = new Stack<>(); try { q." + read + "(); } catch (EmptyStackException ex) { return; }");
        assertThat(RuleTests.lines(rule, handled)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ArrayBlockingQueue", "LinkedBlockingQueue", "LinkedBlockingDeque"})
    public void distinguishesAddFromOfferAndTracksFreeCapacity(String type) {
        QueueCapacityExceededRule rule = new QueueCapacityExceededRule();
        String base = "BlockingQueue<Integer> q = new " + type + "<>(2); q.put(1); ";
        assertThat(RuleTests.lines(rule, sample(base + "q.addAll(List.of(2, 3));"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, sample(base + "q.take(); q.addAll(List.of(2, 3));"))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(base + "q.add(2); q.offer(3); q.add(4);"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, sample(base + "q.add(2); q.offer(3);"))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(base.replace(type, "PriorityBlockingQueue")
                + "q.addAll(List.of(2, 3));"))).isEmpty();
    }

    @Test
    public void shouldNotApplyJdkSemanticsToAMethodWithTheSameName() {
        String own = """
                class ArrayDeque<T> {
                    public T pop() { return null; }
                    public void push(T value) {}
                }
                class Tasks {
                    public void run() {
                        ArrayDeque<String> tasks = new ArrayDeque<>();
                        tasks.pop();
                        tasks.push(null);
                    }
                }
                """;
        assertThat(RuleTests.lines(new EmptyQueueReadRule(), own)).isEmpty();
        assertThat(RuleTests.lines(new NullQueueElementRule(), own)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PriorityQueue", "PriorityBlockingQueue"})
    public void relativeRankNeedsOrderBeforeSelection(String type) {
        PriorityQueueTraversalRule rule = new PriorityQueueTraversalRule();
        String init = "Queue<Integer> q = new " + type + "<>(); q.addAll(List.of(1,8,2,9,10,3,4)); ";
        assertThat(RuleTests.lines(rule, sample(init + "q.stream().skip(1).findFirst();"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, sample(init + "q.stream().mapToInt(Integer::intValue).limit(3).sum();"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, sample(init + "q.stream().sorted().limit(3).toList();"))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(init + "q.stream().unordered().limit(2).toList();"))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(init + "q.forEach(System.out::println);"))).isEmpty();
        String copy = init + "List<Integer> items = new ArrayList<>(q); ";
        assertThat(RuleTests.lines(rule, sample(copy + "items.get(1);"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, sample(copy + "items.sort(null); items.get(1);"))).isEmpty();
    }

    @Test
    public void checksActualItemAndLeavesExplicitOrderingOrComparableAlone() {
        NonComparableQueueItemRule rule = new NonComparableQueueItemRule();
        String bad = sample("Queue<long[]> q = new PriorityQueue<>(8); q.offer(new long[2]);");
        assertThat(RuleTests.lines(rule, bad)).containsExactly(5);
        assertThat(RuleTests.lines(rule, bad.replace("(8)", "(8, Comparator.comparingLong(x -> x[0]))"))).isEmpty();
        String job = """
                import java.util.*;
                class Task implements Comparable<Task> {
                    public int compareTo(Task other) { return 0; }
                    public void push() {
                        Queue<Task> tasks = new PriorityQueue<>();
                        tasks.add(new Task());
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, job)).isEmpty();
        assertThat(RuleTests.lines(rule, job.replace(" implements Comparable<Task>", ""))).containsExactly(6);
    }

    @Test
    public void multipleCellsMustStillShareAReferenceAtThePointOfMutation() {
        int[][] rows = new int[4][];
        Arrays.fill(rows, new int[2]);
        rows[0][1] = 4;
        assertThat(rows[2][1]).isEqualTo(4);
        SharedMutableFillRule rule = new SharedMutableFillRule();
        String init = "int[][] rows = new int[4][]; Arrays.fill(rows, 1, 4, new int[2]); ";
        assertThat(RuleTests.lines(rule, sample(init + "rows[1][0]++;"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, sample(init + "rows[1] = new int[2]; rows[1][0]++;"))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(init.replace("1, 4", "1, 2") + "rows[1][0]++;"))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(init + "int[] row = rows[1]; row[1] = 0;"))).containsExactly(5);
        String copy = "List<StringBuilder> items = new ArrayList<>(Collections.nCopies(6, new StringBuilder())); ";
        assertThat(RuleTests.lines(rule, sample(copy + "items.get(0).append(4);"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, sample(copy + "items.get(0).length();"))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(copy + "items.set(0, new StringBuilder()); items.get(0).append(1);"))).isEmpty();
    }

    @Test
    public void countsTheSameQueueAndRespectsSnapshotsAndRotations() {
        MovingQueueSizeRule rule = new MovingQueueSizeRule();
        String init = "Queue<Long> tasks = new LinkedList<>(List.of(1L, 2L)); Queue<Long> current = tasks; ";
        String loop = "for (int i = 0; i < tasks.size(); ++i) { current.poll(); }";
        assertThat(RuleTests.lines(rule, sample(init + loop))).containsExactly(5);
        assertThat(RuleTests.lines(rule, sample(init + "int n = tasks.size(); " + loop.replace("tasks.size()", "n")))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(init.replace("= tasks;", "= new LinkedList<>();") + loop))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(init + loop.replace("current.poll()", "tasks.offer(current.remove())")))).isEmpty();
    }

    @Test
    public void checksRejectedNullsInsideCollectionConstructorsAndBulkOperations() {
        NullQueueElementRule rule = new NullQueueElementRule();
        String code = sample("List<String> initial = Arrays.asList(\"a\", null); Queue<String> q = new ArrayDeque<>(initial);");
        assertThat(RuleTests.lines(rule, code)).containsExactly(5);
        assertThat(RuleTests.lines(rule, code.replace("ArrayDeque", "LinkedList"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("(initial)", "(); q.addAll(initial)"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, code.replace("null", "\"b\""))).isEmpty();
    }

    @Test
    public void recognizesLegacyClearingAndSortedArraySnapshots() {
        String code = sample("Stack<Integer> s = new Stack<>(); s.push(3); s.removeAllElements(); s.peek();");
        assertThat(RuleTests.lines(new EmptyStackReadRule(), code)).containsExactly(5);
        String copy = "PriorityQueue<Integer> q = new PriorityQueue<>(List.of(1,8,2,9,10,3,4)); "
                + "Integer[] slots = q.toArray(Integer[]::new); ";
        PriorityQueueTraversalRule order = new PriorityQueueTraversalRule();
        assertThat(RuleTests.lines(order, sample(copy + "int second = slots[1];"))).containsExactly(5);
        assertThat(RuleTests.lines(order, sample(copy + "Arrays.sort(slots); int second = slots[1];"))).isEmpty();
    }
}
