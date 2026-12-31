package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.performance.ArrayCopyForElementRule;
import ru.akvine.zond.rules.performance.FrequencyInLoopRule;
import ru.akvine.zond.rules.performance.IndexOfInLoopRule;
import ru.akvine.zond.rules.performance.ListContainsInLoopRule;
import ru.akvine.zond.rules.performance.RebuiltLookupInLoopRule;
import ru.akvine.zond.rules.performance.RepeatedComputationRule;
import ru.akvine.zond.rules.performance.StreamInLoopRule;

public class RepeatedTraversalPrecisionTest {
    @Test
    public void countsOnCollectionsAndMapViewsInLoopsAndLambdas() {
        assertThat(RuleTests.lines(new FrequencyInLoopRule(), """
                import static java.util.Collections.frequency;
                class Report {
                    public void build(List<String> labels, Map<Long, String> events) {
                        for (String label : labels) {
                            emit(Collections.frequency(labels, label));
                            emit(java.util.Collections.frequency(events.values(), label));
                        }
                        labels.stream().map(label -> frequency(labels, label)).forEach(this::emit);
                        emit(frequency(labels, "OK"));
                    }
                }
                """)).containsExactly(5, 6, 8);
    }

    @Test
    public void duplicateCheckExplainsWhenOrderMatters() {
        assertThat(RuleTests.check(new FrequencyInLoopRule(), """
                class Validation {
                    public void validate(List<String> codes) {
                        codes.forEach(code -> {
                            if (Collections.frequency(codes, code) > 1) {
                                throw new IllegalStateException(code);
                            }
                        });
                    }
                }
                """)).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("HashSet.add", "в исходном порядке", "Map.merge"));
    }

    @Test
    public void skipsFixedInputsLocalCollectionsAndUnrelatedOverloads() {
        assertThat(RuleTests.lines(new FrequencyInLoopRule(), """
                import static java.util.Collections.*;
                class Report {
                    public int frequency(List<String> items, String value) { return 0; }
                    public void build(List<String> labels) {
                        List<String> constants = List.of("A", "B");
                        for (String label : labels) {
                            List<String> parts = partsOf(label);
                            emit(Collections.frequency(parts, "x"));
                            emit(Collections.frequency(constants, label));
                            emit(frequency(labels, label));
                            emit(metrics.frequency(labels, label));
                        }
                        labels.stream().map(label -> Collections.frequency(labels, label));
                        Optional.of("A").map(label -> Collections.frequency(labels, label));
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void simpleCounterBoundsPreserveOverflowAndAssignments() {
        assertThat(RuleTests.lines(new FrequencyInLoopRule(), """
                class Report {
                    public void build(List<Integer> data) {
                        for (int i = 0; i < 20; i++) { emit(Collections.frequency(data, i)); }
                        for (int i = 20; i > 0; i--) { emit(Collections.frequency(data, i)); }
                        for (long i = 0; i <= 20; ++i) { emit(Collections.frequency(data, i)); }
                        for (int i = 2147483640; i <= 2147483647; i++) { emit(Collections.frequency(data, i)); }
                        for (int i = 0; i < 2; i++) {
                            emit(Collections.frequency(data, i));
                            if (retry()) { i = 0; }
                        }
                    }
                }
                """)).containsExactly(5, 6, 8);
    }

    @Test
    public void keepsAnUnboundedOuterIterationAndStopsAtLocalInput() {
        assertThat(RuleTests.lines(new FrequencyInLoopRule(), """
                class Report {
                    public void build(List<Integer> data) {
                        for (int key : data) {
                            List<Integer> local = page(key);
                            for (int i = 0; i < 2; i++) {
                                emit(Collections.frequency(data, i));
                                emit(Collections.frequency(local, i));
                            }
                        }
                        for (int item : List.of(1, 2)) { emit(Collections.frequency(data, item)); }
                        data.stream().limit(10).forEach(item -> emit(Collections.frequency(data, item)));
                        data.stream().limit(10).flatMap(this::items).forEach(item -> emit(Collections.frequency(data, item)));
                        data.stream().limit(10).collect(Collectors.toMap(i -> i, i -> Collections.frequency(data, i)));
                    }
                }
                """)).containsExactly(6, 12);
    }

    @Test
    public void stopsAtReturnOrBreakButLambdaReturnIsPerElement() {
        assertThat(RuleTests.lines(new FrequencyInLoopRule(), """
                class Report {
                    public int build(List<Integer> data) {
                        for (int key : data) {
                            emit(Collections.frequency(data, key));
                            break;
                        }
                        data.forEach(i -> { emit(Collections.frequency(data, i)); return; });
                        for (int key : data) {
                            return Collections.frequency(data, key);
                        }
                        return 0;
                    }
                }
                """)).containsExactly(7);
    }

    @Test
    public void repeatedArrayConversionPreservesCharacterAndByteDistinction() {
        assertThat(RuleTests.lines(new ArrayCopyForElementRule(), """
                class Formatter {
                    public void render(String text, List<String> names, Map<Long, String> events, int n) {
                        for (int i = 0; i < n; i++) {
                            use(text.toCharArray()[i]);
                            use(text.getBytes(StandardCharsets.UTF_8)[i]);
                            use(names.toArray()[i]);
                            use(events.keySet().toArray(Long[]::new)[i]);
                            use(names.toArray(new String[0])[i]);
                        }
                    }
                }
                """)).containsExactly(4, 5, 6, 7, 8);
    }

    @Test
    public void noReadWarningForWritesChangingEncodingAndDifferentInputs() {
        assertThat(RuleTests.lines(new ArrayCopyForElementRule(), """
                class Formatter {
                    public void render(List<String> names, String text, Custom custom, List<Charset> encodings) {
                        char[] chars = text.toCharArray();
                        for (Charset c : encodings) {
                            use(chars[0]);
                            use(text.getBytes(c)[0]);
                            use(custom.toArray()[0]);
                            text.toCharArray()[0] = 'a';
                            (text.toCharArray()[0]) = 'x';
                            use(names.toArray(existingBuffer)[0]);
                            names.toArray()[0] = "test";
                            use(text.charAt(0));
                        }
                        for (String name : names) { use(name.toCharArray()[0]); }
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void flagsOneUseCopiesButLeavesCapacityConstructorsAndSnapshotsAlone() {
        assertThat(RuleTests.lines(new RebuiltLookupInLoopRule(), """
                class View {
                    public void build(List<String> data, Set<String> ids, Map<String, Integer> index) {
                        Set<String> available = new HashSet<>(data);
                        for (String key : data) {
                            use(new HashSet<>(data).contains(key));
                            use(new java.util.ArrayList<>(ids).get(0));
                            use(new LinkedHashMap<>(index).get(key));
                            use(new ArrayList<String>(100).contains(key));
                            use(new ArrayList<>(data));
                            use(new Snapshot(data).contains(key));
                            List<String> parts = partsOf(key);
                            use(new HashSet<>(parts).contains(key));
                            use(available.contains(key));
                        }
                    }
                }
                """)).containsExactly(5, 6, 7);
    }

    @Test
    public void skipsReassignedInputsAndSingleAttempt() {
        assertThat(RuleTests.lines(new RebuiltLookupInLoopRule(), """
                class View {
                    public boolean match(List<String> keys, List<String> items) {
                        for (String key : keys) {
                            items = load(key);
                            use(new HashSet<>(items).contains(key));
                        }
                        for (String key : keys) {
                            return new HashSet<>(keys).contains(key);
                        }
                        return false;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void streamCostDependsOnInputBeforeLimitAndTerminalOperation() {
        assertThat(RuleTests.lines(new StreamInLoopRule(), """
                class Batch {
                    public void report(List<Order> orders, List<String> names) {
                        for (Order order : orders) {
                            use(names.stream().count());
                            use(names.stream().map(String::trim).count());
                            use(names.stream().filter(String::isEmpty).count());
                            use(names.stream().findFirst());
                            use(names.stream().limit(2).filter(String::isEmpty).toList());
                            use(names.stream().filter(String::isEmpty).limit(2).toList());
                            use(names.stream().skip(order.offset()).findFirst());
                            names.stream().map(String::trim);
                            Stream<String> unused = names.stream().filter(String::isEmpty);
                            use(names.stream().sorted().findFirst());
                            use(names.stream().skip(1).findFirst());
                        }
                        orders.stream().collect(Collectors.toMap(Order::id, order -> names.stream().count()));
                    }
                }
                """)).containsExactly(6, 9, 10, 13);
    }

    @Test
    public void repeatedComputationRespectsExpressionBoundariesAndArguments() {
        assertThat(RuleTests.lines(new RepeatedComputationRule(), """
                class Checker {
                    public void check(String left, String right, OrderRepository orders) {
                        for (int i = left.trim().length(); i < left.trim().length(); i++) { use(i); }
                        use(orders.findById(1), orders.findById(2));
                        use(left.trim(), right.trim());
                        use(orders.findById(1), orders.findById(1));
                        use(left.trim(), left.trim(), left.trim());
                        use(left.trim());
                        use(left.trim());
                        use(left, right);
                        use(orders.save(left), orders.save(left));
                        use(orders.readById(1), orders.readById(1));
                        use(orders.readById(ids.next()), orders.readById(ids.next()));
                    }
                }
                """)).containsExactly(6, 7, 12);
    }

    @Test
    public void projectAndNestedClassesCanHideJdkNames() {
        String code = """
                import app.HashSet;
                class Collections {
                    public static int frequency(List<String> labels, String key) { return 1; }
                }
                class Report {
                    public void build(List<String> labels) {
                        for (String key : labels) {
                            emit(Collections.frequency(labels, key));
                            emit(java.util.Collections.frequency(labels, key));
                            emit(new HashSet<>(labels).contains(key));
                            emit(new java.util.HashSet<>(labels).contains(key));
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new FrequencyInLoopRule(), code)).containsExactly(9);
        assertThat(RuleTests.lines(new RebuiltLookupInLoopRule(), code)).containsExactly(11);
    }

    @Test
    public void linearCountOnConcurrentSourcesAndFixedMapViews() {
        assertThat(RuleTests.lines(new StreamInLoopRule(), """
                class Report {
                    public void build(List<String> keys, ConcurrentHashMap<String, Row> rows, ConcurrentLinkedQueue<Row> q) {
                        Map<Integer, String> fixed = Map.of(1, "A", 2, "B");
                        for (String key : keys) {
                            emit(rows.values().stream().count());
                            emit(q.stream().count());
                            emit(fixed.values().stream().filter(String::isEmpty).count());
                        }
                    }
                }
                """)).containsExactly(5, 6);
    }

    @Test
    public void assignmentsOutsideLoopDoNotInvalidateStableInputs() {
        assertThat(RuleTests.lines(new FrequencyInLoopRule(), """
                class Index {
                    List<String> data;
                    public int count(List<String> keys, List<String> rows) {
                        rows = initialize();
                        for (String key : keys) {
                            this.data = load(key);
                            emit(Collections.frequency(this.data, key));
                            emit(Collections.frequency(rows, key));
                        }
                        for (int i = 0; i < Collections.frequency(rows, "x"); i++) { emit(i); }
                        return 0;
                    }
                }
                """)).containsExactly(8, 10);
    }

    @Test
    public void aSingleArrayArgumentDoesNotProveAShortList() {
        assertThat(RuleTests.lines(new ListContainsInLoopRule(), """
                class Index {
                    public void build(String[] names, List<String> keys) {
                        List<String> rows = Arrays.asList(names);
                        List<String> fixed = Arrays.asList("A", "B");
                        for (String key : keys) {
                            emit(rows.contains(key));
                            emit(fixed.contains(key));
                        }
                    }
                }
                """)).containsExactly(6);
    }

    @Test
    public void searchesShareBoundsEarlyExitAndCollectionChecks() {
        String code = """
                class Index {
                    public int run(List<String> keys, List<String> rows, Map<Integer, String> map) {
                        List<String> options = List.of("ready", "waiting");
                        for (String key : keys) {
                            use(options.indexOf(key));
                            use(options.contains(key));
                            use(rows.contains(key));
                            use(map.containsValue(key));
                            use(rows.indexOf(key));
                        }
                        for (int i = 0; i < 10; i++) {
                            use(rows.indexOf(i));
                            use(rows.contains(i));
                            use(map.containsValue(i));
                        }
                        for (String key : keys) {
                            return rows.contains(key) ? rows.indexOf(key) : -1;
                        }
                        return -1;
                    }
                }
                """;
        assertThat(RuleTests.lines(new ListContainsInLoopRule(), code)).containsExactly(7, 8);
        assertThat(RuleTests.lines(new IndexOfInLoopRule(), code)).containsExactly(9);
    }

    @Test
    public void exitOnNonNullElementNeedsProofForAllWritesAndAliases() {
        String code = """
                import java.util.*;
                class Invoice {
                    public int count(List<String> source, int n) {
                        List<String> keys = new ArrayList<>();
                        for (int i=0; i<n; i++) {
                            keys.add(new String("item"));
                        }
                        %s
                        int result=0;
                        for (String key : keys) {
                            result+=Collections.frequency(source,key);
                            if (key!=null) {
                                break;
                            }
                        }
                        return result;
                    }
                    public void mutate(List<String> target) { target.add(null); }
                }
                """;
        FrequencyInLoopRule frequency = new FrequencyInLoopRule();
        for (String guard : java.util.List.of("key!=null", "null!=key", "Objects.nonNull(key)")) {
            assertThat(RuleTests.lines(frequency, code.formatted("keys.size();").replace("key!=null", guard))).isEmpty();
        }
        for (String change : java.util.List.of("keys.add(null);", "keys.addAll(source);", "keys.set(0,null);",
                "mutate(keys);", "List<String> alias=keys; alias.add(null);", "keys.replaceAll(k->null);")) {
            assertThat(RuleTests.lines(frequency, code.formatted(change))).as(change).hasSize(1);
        }
        assertThat(RuleTests.lines(frequency, code.formatted("").replace("key!=null", "key==null"))).hasSize(1);
        assertThat(RuleTests.lines(frequency, code.formatted("").replace("if (key", "key=null; if (key"))).hasSize(1);
    }

    @Test
    public void recordAccessorsPreserveSizeButNotAfterFiltering() {
        String code = """
                import java.util.List;
                record Batch(List<String> rows) {}
                class Join {
                    public long cost(Batch batch, List<String> keys) {
                        long total=0;
                        for (String key : keys) {
                            total+=batch.rows().stream().filter(key::equals)%s.count();
                        }
                        return total;
                    }
                }
                """;
        StreamInLoopRule stream = new StreamInLoopRule();
        assertThat(RuleTests.check(stream, code.formatted(".limit(0)"))).isEmpty();
        assertThat(RuleTests.check(stream, code.formatted(""))).hasSize(1);
        assertThat(RuleTests.check(stream, code.formatted("").replace(".filter(key::equals)", ""))).isEmpty();
    }
}
