package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.streams.ToMapWithoutMergeRule;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class StreamUniquenessPrecisionTest {
    private final ToMapWithoutMergeRule rule = new ToMapWithoutMergeRule();

    @Test
    public void verifiesThatDistinctMayBeSkippedForAnIdentityMap() {
        String first = new String("same");
        String second = new String("same");
        Map<String, Integer> byReference = new IdentityHashMap<>();
        byReference.put(first, 1);
        byReference.put(second, 2);
        assertThatThrownBy(() -> byReference.keySet().stream().distinct()
                .collect(Collectors.toMap(Function.identity(), byReference::get)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Duplicate key");
        Map<String, Integer> byValue = new HashMap<>(byReference);
        assertThat(byValue.keySet().stream().collect(Collectors.toMap(Function.identity(), byValue::get)))
                .hasSize(1);
        assertThat(byReference.keySet().stream().map(Function.identity()).distinct()
                .collect(Collectors.toMap(Function.identity(), byReference::get))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"toMap", "toUnmodifiableMap", "toConcurrentMap"})
    public void provesUniquenessUntilTheEnumProjectionCanIntroduceRepeats(String collector) {
        assertThat(RuleTests.lines(rule, """
                import java.util.*;
                import java.util.stream.*;
                class Keys {
                    public enum Status { RED, BLUE }
                    public static class Other {
                        public static List<Status> values() { return List.of(Status.RED, Status.RED); }
                    }
                    public void check(Map<Integer,Status> table) {
                        Stream<Status> items = Arrays.stream(Status.values());
                        items.filter(Objects::nonNull).collect(Collectors.COLLECT(Status::name, t -> t));
                        List.of(Status.values()).stream().collect(Collectors.COLLECT(t -> t.ordinal(), t -> t));
                        Arrays.stream(Status.class.getEnumConstants()).collect(Collectors.COLLECT(Status::name, t -> t));
                        EnumSet.allOf(Status.class).stream().collect(Collectors.COLLECT(t -> t.ordinal(), t -> t));
                        table.values().stream().distinct().collect(Collectors.COLLECT(Status::name, t -> t));
                        table.values().stream().collect(Collectors.COLLECT(Status::name, t -> t));
                        table.values().stream().sorted().collect(Collectors.COLLECT(t -> t.ordinal(), t -> t));
                        Other.values().stream().collect(Collectors.COLLECT(Status::name, t -> t));
                        Stream.of(Status.values()).map(t -> Status.RED).collect(Collectors.COLLECT(Status::name, t -> t));
                        Stream.of(Status.values()).flatMap(t -> Stream.of(t, t)).collect(Collectors.COLLECT(t -> t, t -> t));
                    }
                }
                """.replace("COLLECT", collector))).containsExactly(15, 16, 17, 18, 19);
    }

    @ParameterizedTest
    @ValueSource(strings = {"new IdentityHashMap<>()", "new TreeMap<>(comparison)"})
    public void keepsTheEquivalenceRelationThroughViewsAndCopies(String initial) {
        assertThat(RuleTests.lines(rule, """
                import java.util.*;
                import java.util.stream.*;
                import java.util.function.*;
                class Keys {
                    public void check(Comparator<String> comparison) {
                        Map<String, Integer> table = INITIAL;
                        Map<String, Integer> alias = table;
                        Set<String> keys = alias.keySet();
                        Set<Map.Entry<String, Integer>> entries = Collections.unmodifiableMap(alias).entrySet();
                        keys.stream().collect(Collectors.toMap(Function.identity(), t -> t));
                        keys.stream().distinct().collect(Collectors.toMap(Function.identity(), t -> t));
                        entries.stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
                        Collections.synchronizedMap(table).keySet().stream().collect(Collectors.toMap(t -> t, t -> t));
                        List.copyOf(keys).stream().collect(Collectors.toMap(t -> t, t -> t));
                        new ArrayList<>(keys).stream().collect(Collectors.toMap(t -> t, t -> t));
                        entries.stream().map(Map.Entry::getKey).collect(Collectors.toMap(t -> t, t -> t));
                        List.copyOf(keys).stream().distinct().collect(Collectors.toMap(t -> t, t -> t));
                        keys.stream().map(Function.identity()).distinct().collect(Collectors.toMap(t -> t, t -> t));
                        Set.copyOf(keys).stream().collect(Collectors.toMap(t -> t, t -> t));
                    }
                }
                """.replace("INITIAL", initial))).containsExactly(10, 11, 12, 13, 14, 15, 16);
    }

    @Test
    public void distinguishesAReadOnlyProjectionFromAnEditedList() {
        assertThat(RuleTests.lines(rule, """
                import java.util.*;
                import java.util.stream.*;
                class Keys {
                    public void check(Map<String, Integer> table) {
                        List<String> keys = new ArrayList<>(table.keySet());
                        keys.add("more");
                        keys.stream().collect(Collectors.toMap(t -> t, t -> t));
                        List<String> copy = new ArrayList<>(table.keySet());
                        copy.stream().collect(Collectors.toMap(t -> t, t -> t));
                        Set<Map.Entry<String, Integer>> entries = table.entrySet();
                        entries.stream().map(Map.Entry::getKey).collect(Collectors.toMap(t -> t, t -> t));
                        entries.stream().map(Map.Entry::getValue).collect(Collectors.toMap(t -> t, t -> t));
                    }
                }
                """)).containsExactly(7, 12);
    }

    @Test
    public void followsBranchesAndUsesTheMapAtTheTimeOfCreatingTheView() {
        assertThat(RuleTests.lines(rule, """
                import java.util.*;
                import java.util.stream.*;
                class Keys {
                    public void check(Map<String, Integer> table, boolean condition) {
                        table = new IdentityHashMap<>();
                        Set<String> old = table.keySet();
                        table = new HashMap<>();
                        old.stream().collect(Collectors.toMap(t -> t, t -> t));
                        table.keySet().stream().collect(Collectors.toMap(t -> t, t -> t));
                        if (condition) { table = new IdentityHashMap<>(); }
                        table.keySet().stream().collect(Collectors.toMap(t -> t, t -> t));
                        table = condition ? new LinkedHashMap<>() : new HashMap<>();
                        table.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
                        Stream<String> ids = table.keySet().stream();
                        ids = Stream.of("one", "one");
                        ids.collect(Collectors.toMap(t -> t, t -> t));
                        List<String> copy = new ArrayList<>(table.keySet());
                        copy.stream().collect(Collectors.toMap(t -> t, t -> t));
                        copy.add("later");
                    }
                }
                """)).containsExactly(8, 11, 16);
    }

    @Test
    public void laterCollectionPreservesTheEqualityOfTheProducedMap() {
        assertThat(RuleTests.lines(rule, """
                import java.util.*;
                import java.util.function.*;
                import java.util.stream.*;
                class Keys {
                    public record Item(String id) {}
                    public void build(List<Item> items, Set<String> wanted) {
                        Map<String, Item> byId = items.stream().collect(Collectors.toMap(Item::id, Function.identity()));
                        byId.entrySet().stream().filter(e -> wanted.contains(e.getKey()))
                                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
                        byId.entrySet().stream().collect(Collectors.toMap(e -> e.getValue(), Map.Entry::getKey));
                    }
                }
                """)).containsExactly(7, 10);
    }

    @ParameterizedTest
    @ValueSource(strings = {"toMap", "toUnmodifiableMap", "toConcurrentMap"})
    public void considersMapFactoriesAndFinishingFunctions(String destination) {
        assertThat(RuleTests.lines(rule, """
                import java.util.*;
                import java.util.concurrent.*;
                import java.util.function.*;
                import java.util.stream.*;
                class Keys {
                    public void inspect(List<String> rows, boolean custom) {
                        Supplier<Map<String, Integer>> factory = IdentityHashMap::new;
                        Map<String,Integer> byValue = rows.stream().collect(Collectors.toMap(s -> s, s -> 1, Integer::sum));
                        Map<String,Integer> byRef = rows.stream().collect(Collectors.toMap(s -> s, s -> 1, Integer::sum, factory));
                        Map<String,Integer> mixed = rows.stream().collect(Collectors.toMap(s -> s, s -> 1, Integer::sum, custom ? factory : HashMap::new));
                        byValue.keySet().stream().collect(Collectors.DEST(s -> s, s -> s));
                        byRef.keySet().stream().collect(Collectors.DEST(s -> s, s -> s));
                        mixed.keySet().stream().collect(Collectors.DEST(s -> s, s -> s));
                        Map<String, List<String>> groups = rows.stream().collect(Collectors.groupingBy(Function.identity()));
                        Map<String, List<String>> refs = rows.stream().collect(Collectors.groupingBy(Function.identity(), IdentityHashMap::new, Collectors.toList()));
                        groups.entrySet().stream().collect(Collectors.DEST(e -> e.getKey(), Map.Entry::getValue));
                        refs.entrySet().stream().collect(Collectors.DEST(e -> e.getKey(), Map.Entry::getValue));
                        Collector<String,?,Map<String,Integer>> c = Collectors.toMap(s -> s, s -> 1, Integer::sum, LinkedHashMap::new);
                        rows.stream().collect(Collectors.collectingAndThen(c, Collections::unmodifiableMap))
                                .entrySet().stream().collect(Collectors.DEST(Map.Entry::getKey, Map.Entry::getValue));
                        Set<String> safe = rows.stream().collect(Collectors.toCollection(HashSet::new));
                        Set<String> others = rows.stream().collect(Collectors.toCollection(() -> Collections.newSetFromMap(new IdentityHashMap<>())));
                        safe.stream().collect(Collectors.DEST(Function.identity(), s -> s));
                        others.stream().collect(Collectors.DEST(Function.identity(), s -> s));
                    }
                }
                """.replace("DEST", destination))).containsExactly(12, 13, 17, 24);
    }

    @Test
    public void exercisesTheCollectorSupplierWithEqualStringsInTheJdk() {
        java.util.List<String> input = java.util.List.of(new String("row"), new String("row"));
        Map<String, Integer> standard = input.stream()
                .collect(Collectors.toMap(Function.identity(), item -> 1, Integer::sum));
        Map<String, Integer> identity = input.stream()
                .collect(Collectors.toMap(Function.identity(), item -> 1, Integer::sum, IdentityHashMap::new));
        assertThat(standard).hasSize(1);
        assertThat(identity).hasSize(2);
        assertThatThrownBy(() -> identity.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Duplicate key");
    }
}
