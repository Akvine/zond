package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.NullableDereferenceRule;

import static org.assertj.core.api.Assertions.assertThat;

public class MapCoveragePrecisionTest {
    @Test
    public void aSnapshotContainsEveryOriginalKeyOnlyWhileTheIndexAndElementsAreStable() {
        String source = """
                import java.util.*;
                @Getter class Item { String id, code; double amount; }
                class Orders {
                    void run(List<Item> items) {
                        Map<String, Double> index = new HashMap<>();
                        List<Item> rows = items.stream().peek(x -> index.put(x.getId(), x.getAmount()))
                                .collect(Collectors.toList());
                        Map<String, Double> original = Map.copyOf(index);
                        index.clear();
                        rows = rows.stream().peek(item -> {
                            Double amount = original.get(item.getId());
                            item.setAmount(1.0);
                            amount.toString();
                        }).toList();
                    }
                }
                """;
        assertThat(RuleTests.check(new NullableDereferenceRule(), source)).isEmpty();
        for (String changed : new String[] {
                source.replace("index.clear();", "rows.add(new Item());"),
                source.replace("Map<String, Double> original", "index.clear(); Map<String, Double> original"),
                source.replace("item.getId()", "item.getCode()"),
                source.replace("Double amount =", "item.setId(null); Double amount ="),
                source.replace("x -> index.put", "x -> { if (x != null) index.put").replace("getAmount()))", "getAmount()); })"),
                source.replace("rows.stream()", "items.stream()"),
                source.replace("Map.copyOf(index)", "new HashMap<>(index)"),
                source.replace("double amount;", "double amount; String getId() { return next(); }")
        }) {
            assertThat(RuleTests.lines(new NullableDereferenceRule(), changed)).as(changed).containsExactly(13);
        }
    }

    @Test
    public void verifiesAllConstructorsAndTheActualMapFactory() {
        String source = """
                enum State { READY, DONE }
                class Registry {
                    private final Map<State, Runnable> actions;
                    Registry(Runnable job) {
                        this.actions = Map.of(State.READY, job, State.DONE, job);
                    }
                    Registry(Runnable first, Runnable second) {
                        actions = Map.ofEntries(Map.entry(State.READY, first), Map.entry(State.DONE, second));
                    }
                    void run(State key) {
                        Runnable action = actions.get(key);
                        action.run();
                        actions.get(key).run();
                    }
                }
                """;
        assertThat(RuleTests.check(new NullableDereferenceRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new NullableDereferenceRule(), source.replace(", State.DONE, job", "")))
                .containsExactlyInAnyOrder(12, 13);
        assertThat(RuleTests.lines(new NullableDereferenceRule(), source.replace("final Map", "Map")))
                .containsExactlyInAnyOrder(12, 13);
        assertThat(RuleTests.check(new NullableDereferenceRule(), "import other.Map; " + source)).isEmpty();
        assertThat(RuleTests.lines(new NullableDereferenceRule(), source.replace("Map.of(", "other.Map.of(")))
                .containsExactlyInAnyOrder(12, 13);
    }
}
