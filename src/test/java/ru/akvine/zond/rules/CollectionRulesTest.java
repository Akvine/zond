package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.FixedSizeListModificationRule;
import ru.akvine.zond.rules.logical.ImmutableCollectionModificationRule;
import ru.akvine.zond.rules.logical.IteratorNextWithoutHasNextRule;
import ru.akvine.zond.rules.logical.ListGetFirstWithoutCheckRule;
import ru.akvine.zond.rules.performance.LinkedListGetInLoopRule;
import ru.akvine.zond.rules.performance.ListContainsInLoopRule;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Правила jr:66 - jr:71: работа с коллекциями
 */
class CollectionRulesTest {

    @Test
    public void listGetFirstWithoutCheck() {
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), """
                class Sample {
                    String first(List<String> names, List<String> checked, Map<Integer, String> map) {
                        String a = names.get(0);
                        String b = repository.findAll().get(0);
                        String c = names.stream().sorted().toList().get(0);
                        if (!checked.isEmpty()) {
                            return checked.get(0);
                        }
                        String d = map.get(0);
                        String e = names.get(1);
                        return a;
                    }
                }
                """)).containsExactly(3, 4, 5);
    }

    @Test
    public void listFilledJustAboveIsNotEmpty() {
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), """
                class Sample {
                    String added(List<String> names, String name) {
                        List<String> seen = new ArrayList<>(names);
                        seen.add(name);
                        if (name.isEmpty()) {
                            return seen.get(0);
                        }
                        return seen.get(0);
                    }
                    String created(String first, String second) {
                        List<String> pair = List.of(first, second);
                        return pair.get(0);
                    }
                    String cleared(List<String> names, String name) {
                        List<String> seen = new ArrayList<>(names);
                        seen.add(name);
                        seen.clear();
                        return seen.get(0);
                    }
                    String merged(List<String> names, List<String> other) {
                        List<String> all = new ArrayList<>(names);
                        all.addAll(other);
                        return all.get(0);
                    }
                    String conditional(List<String> names, String name) {
                        List<String> seen = new ArrayList<>(names);
                        if (!name.isEmpty()) {
                            seen.add(name);
                        }
                        return seen.get(0);
                    }
                }
                """)).containsExactly(18, 23, 30);
    }

    @Test
    public void groupOfGroupingByIsNotEmpty() {
        // Группа появляется в карте вместе с первым элементом; у partitioningBy обе части есть всегда, и пустые тоже
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), """
                class Sample {
                    List<Order> firstOfEachCustomer(List<Order> orders) {
                        Map<Long, List<Order>> byCustomer = orders.stream()
                                .collect(Collectors.groupingBy(Order::getCustomerId));
                        return byCustomer.values().stream().map(group -> group.get(0)).toList();
                    }
                    void print(List<Order> orders) {
                        Map<Long, List<Order>> byCustomer = orders.stream().collect(groupingBy(Order::getCustomerId));
                        for (List<Order> group : byCustomer.values()) {
                            System.out.println(group.get(0));
                        }
                        byCustomer.forEach((customer, group) -> System.out.println(group.get(0)));
                    }
                    void parts(List<Order> orders) {
                        Map<Boolean, List<Order>> parts = orders.stream().collect(partitioningBy(Order::isPaid));
                        parts.values().forEach(part -> System.out.println(part.get(0)));
                    }
                    void batches(List<List<Order>> batches) {
                        batches.forEach(batch -> System.out.println(batch.get(0)));
                    }
                }
                """)).containsExactly(16, 19);
    }

    @Test
    public void iteratorNextWithoutHasNext() {
        assertThat(RuleTests.lines(new IteratorNextWithoutHasNextRule(), """
                class Sample {
                    String run(Iterator<String> iterator, Iterator<String> checked, List<String> items,
                               List<String> guarded, Scanner scanner) {
                        String a = iterator.next();
                        String b = items.iterator().next();
                        if (checked.hasNext()) {
                            return checked.next();
                        }
                        if (!guarded.isEmpty()) {
                            return guarded.iterator().next();
                        }
                        return scanner.next();
                    }
                }
                """)).containsExactly(4, 5);
    }

    @Test
    public void fixedSizeListModification() {
        assertThat(RuleTests.lines(new FixedSizeListModificationRule(), """
                class Sample {
                    private final List<String> fixed = Arrays.asList("a", "b");
                    void run() {
                        fixed.add("c");
                        List<String> local = Arrays.asList("a");
                        local.remove("a");
                        Arrays.asList("a").clear();
                        local.set(0, "b");
                        List<String> copy = new ArrayList<>(Arrays.asList("a"));
                        copy.add("b");
                        List<String> reassigned = Arrays.asList("a");
                        reassigned = new ArrayList<>();
                        reassigned.add("b");
                    }
                }
                """)).containsExactly(4, 6, 7);
    }

    @Test
    public void immutableCollectionModification() {
        assertThat(RuleTests.lines(new ImmutableCollectionModificationRule(), """
                class Sample {
                    private final Map<String, String> settings = Map.of("a", "b");
                    void run(List<String> source) {
                        settings.put("c", "d");
                        List<String> names = List.of("a");
                        names.add("b");
                        List<String> upper = source.stream().map(String::toUpperCase).toList();
                        upper.sort(null);
                        Collections.emptyList().add("x");
                        Map<String, String> mutable = new HashMap<>(Map.of("a", "b"));
                        mutable.put("c", "d");
                        List<String> collected = source.stream().collect(Collectors.toList());
                        collected.add("x");
                        boolean has = names.contains("a");
                    }
                }
                """)).containsExactly(4, 6, 8, 9);
    }

    @Test
    public void linkedListGetInLoop() {
        assertThat(RuleTests.lines(new LinkedListGetInLoopRule(), """
                class Sample {
                    void run(LinkedList<String> linked, ArrayList<String> array) {
                        List<String> declared = new LinkedList<>();
                        for (int i = 0; i < linked.size(); i++) {
                            use(linked.get(i));
                            use(declared.get(i));
                            use(array.get(i));
                        }
                        use(linked.get(0));
                    }
                }
                """)).containsExactly(5, 6);
    }

    @Test
    public void listContainsInLoop() {
        assertThat(RuleTests.lines(new ListContainsInLoopRule(), """
                class Sample {
                    void run(List<String> names, Set<String> unique, List<String> items) {
                        for (String item : items) {
                            if (names.contains(item)) {
                                use(item);
                            }
                            if (unique.contains(item)) {
                                use(item);
                            }
                            List<String> local = new ArrayList<>();
                            local.contains(item);
                        }
                        items.stream().filter(item -> names.contains(item)).toList();
                        names.contains("x");
                    }
                }
                """)).containsExactly(4, 13);
    }
}
