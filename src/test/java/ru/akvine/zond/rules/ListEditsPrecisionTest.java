package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.CopyOnWriteInLoopRule;
import ru.akvine.zond.rules.performance.LinkedListGetInLoopRule;
import ru.akvine.zond.rules.performance.ListRemoveInLoopRule;
import ru.akvine.zond.rules.performance.ListShiftInLoopRule;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ListEditsPrecisionTest {
    private final ListShiftInLoopRule shift = new ListShiftInLoopRule();
    private final ListRemoveInLoopRule remove = new ListRemoveInLoopRule();
    private final LinkedListGetInLoopRule linked = new LinkedListGetInLoopRule();
    private final CopyOnWriteInLoopRule copy = new CopyOnWriteInLoopRule();

    @Test
    public void staticArgumentAndReceiverSelectDifferentOverloads() {
        List<Integer> data = new ArrayList<>(List.of(21, 0, 17));
        Collection<Integer> items = data;
        assertThat(items.remove(0)).isTrue();
        assertThat(data).containsExactly(21, 17);
        assertThat(data.remove(0)).isEqualTo(21);
        assertThat(data.remove(Integer.valueOf(0))).isFalse();
        String code = """
                import java.util.*;
                class Batch {
                    public static final int FIRST = 0;
                    public void run(List<Integer> input, List<Integer> keys) {
                        List<Integer> values = new ArrayList<>(input);
                        Collection<Integer> items = values;
                        for (Integer key : keys) {
                            values.remove(FIRST);
                            values.remove(key);
                            values.remove(Integer.valueOf(0));
                            items.remove(0);
                            values.remove(values.size() - 2);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(shift, code)).containsExactly(8);
        assertThat(RuleTests.lines(remove, code)).containsExactly(9, 10, 11);
        assertThat(RuleTests.lines(linked, code)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ArrayList", "LinkedList", "CopyOnWriteArrayList"})
    public void reportsTheOperationSpecificToTheActualImplementation(String type) {
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                class Batch {
                    public void edit(List<String> rows) {
                        rows.remove(rows.size() / 2);
                    }
                    public void run(List<String> source) {
                        List<String> data = new %s<>(source);
                        for (String item : source) {
                            edit(data);
                        }
                    }
                }
                """.formatted(type);
        assertThat(RuleTests.lines(linked, code)).hasSize(type.equals("LinkedList") ? 1 : 0);
        assertThat(RuleTests.lines(remove, code)).hasSize(type.equals("ArrayList") ? 1 : 0);
        assertThat(RuleTests.lines(copy, code)).hasSize(type.equals("CopyOnWriteArrayList") ? 1 : 0);
        assertThat(RuleTests.lines(shift, code)).isEmpty();
    }

    @Test
    public void distinguishesAFullReverseDrainFromSelectiveRemoval() {
        String code = """
                import java.util.*;
                class Batch {
                    public void run(ArrayList<String> items, ArrayList<String> other) {
                        for (int i = items.size() - 1; i >= 0; i--) {
                            items.remove(i);
                        }
                        for (int i = other.size() - 1; i >= 0; i--) {
                            if (other.get(i).isBlank()) {
                                other.remove(i);
                            }
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(remove, code)).containsExactly(9);
    }

    @Test
    public void doesNotAssumeThatTheSizeOfOneListIsTheEndOfAnother() {
        String code = """
                import java.util.*;
                class Batch {
                    public void process(ArrayList<String> items, List<String> keys) {
                        for (String key : keys) {
                            items.remove(keys.size() - 1);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(remove, code)).containsExactly(5);
    }

    @Test
    public void appliesTheCallerImplementationToTheLoopBodyAndRespectsSingleExecution() {
        String code = """
                import java.util.*;
                class Batch {
                    public void consume(List<String> rows, List<String> keys) {
                        for (String key : keys) {
                            rows.removeFirst();
                        }
                    }
                    public void run(List<String> source) {
                        List<String> data = new %s<>(source);
                        List<String> alias = Collections.synchronizedList(data);
                        consume(alias, source);
                        source.stream().peek(item -> data.addFirst(item)).count();
                        for (String item : source) {
                            data.addFirst(item);
                            break;
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(shift, code.formatted("LinkedList"))).isEmpty();
        assertThat(RuleTests.lines(shift, code.formatted("ArrayList"))).containsExactly(5);
    }

    @Test
    public void removeByValueUsesLinearSearchOnLinkedListButIteratorRemovalDoesNot() {
        String code = """
                import java.util.*;
                class Batch {
                    public void removeAll(List<String> source, List<String> keys) {
                        List<String> data = new LinkedList<>(source);
                        keys.forEach(data::remove);
                        Iterator<String> cursor = data.iterator();
                        while (cursor.hasNext()) {
                            if (cursor.next().isBlank()) {
                                cursor.remove();
                            }
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(remove, code)).containsExactly(5);
    }
}
