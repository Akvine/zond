package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.FindAllWithoutPagingRule;
import ru.akvine.zond.rules.performance.InMemoryAggregateRule;
import ru.akvine.zond.rules.performance.InMemoryFilteringRule;
import ru.akvine.zond.rules.performance.InMemoryLimitAfterQueryRule;
import ru.akvine.zond.rules.performance.ListLoadedForCountRule;
import ru.akvine.zond.rules.performance.RepositoryCountForExistenceRule;
import ru.akvine.zond.rules.streams.CollectUnboundedStreamRule;
import ru.akvine.zond.rules.support.QueryAnalysis;
import ru.akvine.zond.rules.support.QueryWindow;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.services.FindingFilters;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class QueryWorkPrecisionTest {
    private final FindAllWithoutPagingRule all = new FindAllWithoutPagingRule();
    private final InMemoryFilteringRule filter = new InMemoryFilteringRule();
    private final ListLoadedForCountRule count = new ListLoadedForCountRule();
    private final InMemoryLimitAfterQueryRule cut = new InMemoryLimitAfterQueryRule();
    private final InMemoryAggregateRule aggregate = new InMemoryAggregateRule();
    private final CollectUnboundedStreamRule buffer = new CollectUnboundedStreamRule();
    private final RepositoryCountForExistenceRule exists = new RepositoryCountForExistenceRule();

    @Test
    public void sortingAndUnpagedDoNotBoundTheResult() {
        String code = """
                import org.springframework.data.domain.*;
                class Orders {
                    public void read(OrderRepository orders, Sort byDate, Pageable range, Limit max) {
                        Pageable entire = Pageable.unpaged(byDate);
                        orders.findAll(byDate);
                        orders.findAll(Sort.by("id"));
                        orders.findAll(entire);
                        orders.findAll(Limit.unlimited());
                        orders.findAll(max);
                        orders.findAll(range);
                        orders.findAll(PageRequest.of(0, 10));
                        orders.findAll(filterByStatus, byDate);
                    }
                }
                """;
        assertThat(RuleTests.lines(all, code)).containsExactly(5, 6, 7, 8);
    }

    @Test
    public void topAndFirstInTheSubjectDifferFromNamesAndValuesOfProperties() {
        String code = """
                import java.util.*;
                class History {
                    public void read(OrderRepository orderRepository, List<Long> ids) {
                        orderRepository.findByPageTitle("limit").stream().findFirst();
                        orderRepository.findByLimitedEdition(true).get(0);
                        orderRepository.findFirst3ByStatus("on").get(0);
                        orderRepository.findTop10ByOrderByIdDesc().stream().findFirst();
                        orderRepository.findByFirstName("Page").stream().limit(2).toList();
                        orderRepository.findByIdIn(ids).subList(0, 2);
                        orderRepository.findAllById(ids).getFirst();
                    }
                }
                """;
        assertThat(RuleTests.lines(cut, code)).containsExactly(4, 5, 8);
    }

    @Test
    public void onlyAnOuterLimitRestrictsAllRows() {
        for (String query : List.of(
                "SELECT DISTINCT TOP (4) id FROM orders",
                "WITH ids AS (SELECT id FROM old) SELECT * FROM ids LIMIT :cap",
                "select * from orders order by id offset 3 rows fetch next 2 rows only",
                "select * from orders fetch first row only",
                "select * from orders limit ?, ?")) {
            assertThat(QueryWindow.restricted(SqlTokens.parse(query))).as(query).isTrue();
        }
        for (String query : List.of(
                "select id from orders where title = 'limit 2' /* limit 1 */",
                "select t.limit, t.top from orders t",
                "select t.id from orders t where t.id in (select id from old limit 1)",
                "select id from orders limit all", "select top (100) percent id from orders",
                "select id from orders offset 3", "select id from orders limit -1",
                "with ids as (select id from old limit 5) select * from orders")) {
            assertThat(QueryWindow.restricted(SqlTokens.parse(query))).as(query).isFalse();
        }
    }

    @Test
    public void matchesOverloadAcrossFilesAndReadsTheQueryAnnotation() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "Orders.java", """
                        import java.util.*;
                        import org.springframework.data.domain.*;
                        interface Orders extends JpaRepository<Order, Long> {
                            @Query("select o from Order o where o.name = 'limit 5'")
                            public List<Order> findRecent(String title);
                            @Query(value="SELECT id FROM orders LIMIT 5", nativeQuery=true)
                            public List<Order> findRecent(long id);
                            public List<Order> findByStatus(String title, Pageable range);
                        }
                        """,
                "Report.java", """
                        class Report {
                            public void print(Orders orders, Pageable range) {
                                orders.findRecent("limit").size();
                                orders.findRecent(1L).size();
                                orders.findByStatus("limit", range).size();
                            }
                        }
                        """));
        assertThat(files.stream().flatMap(file -> count.check(file).stream()).map(Violation::line)).containsExactly(3);
    }

    @Test
    public void databaseFileAndLocalCacheHaveDifferentCosts() {
        String code = """
                import java.util.*;
                import java.nio.file.*;
                @Repository class CsvProductRepository {
                    public List<String> findAll() throws Exception { return Files.readAllLines(Path.of("data")); }
                }
                @Repository class CacheRepository {
                    public Map<String, String> cache;
                    public List<String> findAll() { return new ArrayList<>(cache.values()); }
                }
                class Screen {
                    public void run(CsvProductRepository files, CacheRepository cache, ItemRepository items) {
                        files.findAll().subList(0, 2);
                        cache.findAll().stream().limit(2).toList();
                        items.findAll().stream().limit(2).toList();
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(all, code);
        assertThat(findings).extracting(Violation::line).containsExactly(12, 14);
        assertThat(findings.getFirst().message()).contains("файл").doesNotContain("Pageable");
        assertThat(RuleTests.lines(cut, code)).containsExactly(14);
    }

    @Test
    public void keepCursorAndBoundedPublisherSeparateFromMaterializedRows() {
        String code = """
                class Reports {
                    public void run(OrderRepository orders, ItemRepository items) {
                        orders.findAll().take(3).collectList();
                        orders.findAll().collectList().block();
                        items.findAll().stream().limit(3).toList();
                        items.findAll().stream().filter(x -> x.valid());
                    }
                }
                interface OrderRepository extends ReactiveCrudRepository<Order, Long> {
                    public Flux<Order> findAll();
                }
                """;
        assertThat(RuleTests.lines(all, code)).containsExactly(4, 5, 6);
        assertThat(RuleTests.lines(filter, code)).isEmpty();
        assertThat(RuleTests.lines(cut, code)).containsExactly(5);
    }

    @Test
    public void keepsSeparateCallsOnTheSameLineAndChoosesOnlyVisibleRules() {
        SourceFile source = RuleTests.parse(Path.of("Store.java"), """
                class Store {
                    public void run(UserRepository users) {
                        users.findAll().stream()
                            .filter(user -> user.active()).toList();
                        users.findAll().size(); users.findAll().stream().findFirst();
                    }
                }
                """);
        assertThat(QueryAnalysis.of(source)).isSameAs(QueryAnalysis.of(source));
        List<Violation> warnings = new ArrayList<>();
        for (Rule rule : List.of(all, buffer, filter, count, cut)) {
            warnings.addAll(rule.check(source));
        }
        List<Violation> fallback = new ArrayList<>(warnings);
        fallback.removeIf(issue -> !issue.ruleCode().equals(all.code()) && !issue.ruleCode().equals(buffer.code()));
        FindingFilters.mergeQueryWork(fallback);
        assertThat(fallback).extracting(Violation::ruleCode).containsExactly(all.code(), all.code(), all.code());
        FindingFilters.mergeQueryWork(warnings);
        assertThat(warnings).extracting(Violation::ruleCode).containsExactlyInAnyOrder(filter.code(), count.code(), cut.code());
        assertThat(buffer.check(source)).hasSize(1);
    }

    @Test
    public void countOnlyWhenNoOtherOperationNeedsRecords() {
        String code = """
                class Reports {
                    public void run(OrderRepository orders) {
                        List<Order> one = this.orderRepository.findByStatus("ready");
                        List<Order> alias = one;
                        if (!alias.isEmpty()) { send(alias.size()); }
                        List<Order> two = orders.findAllByStatus("draft");
                        if (!two.isEmpty()) { send(two); }
                        orders.findByState("new").iterator().hasNext();
                        List<Order> three = orders.findByState("paid");
                        three = List.of();
                        send(three.size());
                        orders.findByStatus("ready").parallelStream().map(Order::id).count();
                    }
                    public OrderRepository orderRepository;
                }
                """;
        assertThat(RuleTests.lines(count, code)).containsExactly(3, 8, 12);
    }

    @Test
    public void countComparisonIncludesAliasesButExcludesActualCardinalityAndOtherWords() {
        String code = """
                class Totals {
                    public boolean test(OrderRepository orders) {
                        final int one = 1;
                        long rows = orders.countByStatus("secret-phrase");
                        long same = rows;
                        long logged = orders.count();
                        log(logged);
                        return same >= one || orders.counter() > 0 || orders.countryCode() != 0
                             || orders.count() > 1 || logged == 0 || orders.count() == 1;
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(exists, code);
        assertThat(findings).extracting(Violation::line).containsExactly(8);
        assertThat(findings.getFirst().message()).doesNotContain("secret-phrase");
    }

    @Test
    public void measuredRowsGrowOnlyForUnrestrictedReads(@TempDir Path root) throws Exception {
        Map<String, String> cases = new LinkedHashMap<>();
        Map<String, Rule> rules = new LinkedHashMap<>();
        for (String request : List.of("findByStatus()", "findTop4ByStatus()")) {
            for (String use : List.of("rows.size()", "rows.iterator().hasNext()", "rows.getFirst()",
                    "rows.stream().skip(1).limit(2).toList()", "rows.stream().mapToInt(Integer::intValue).sum()",
                    "java.util.Collections.min(rows)", "rows.stream().anyMatch(i -> i == 2)",
                    "rows.stream().filter(i -> i == 2).toList()")) {
                String type = "Read" + cases.size();
                String file = type + ".java";
                Rule selected = use.contains("size()") || use.contains("hasNext()") ? count
                        : use.contains("limit(") || use.contains("getFirst()") ? cut
                        : use.contains("sum()") || use.contains(".min(") ? aggregate : filter;
                rules.put(file, selected);
                cases.put(file, """
                        import java.util.*;
                        import java.util.stream.*;
                        public class %s {
                            public @interface Repository {}
                            @Repository public static class OrderRepository {
                                public int transferred;
                                public int size;
                                public List<Integer> findByStatus() { return read(size); }
                                public List<Integer> findTop4ByStatus() { return read(Math.min(4, size)); }
                                public List<Integer> read(int count) {
                                    return IntStream.range(0, count).boxed().peek(i -> transferred++).toList();
                                }
                            }
                            public static int run(int size) {
                                OrderRepository orders = new OrderRepository();
                                orders.size = size;
                                List<Integer> loaded = orders.%s;
                                List<Integer> rows = loaded;
                                Object answer = %s;
                                return orders.transferred;
                            }
                        }
                        """.formatted(type, request, use));
            }
        }
        try (URLClassLoader loader = RuntimeSamples.compile(root, cases)) {
            for (Map.Entry<String, String> sample : cases.entrySet()) {
                String key = sample.getKey();
                Class<?> type = loader.loadClass(key.replace(".java", ""));
                int small = (int) type.getMethod("run", int.class).invoke(null, 32);
                int large = (int) type.getMethod("run", int.class).invoke(null, 128);
                assertThat(RuleTests.check(rules.get(key), sample.getValue())).as(key).hasSize(large > 2 * small ? 1 : 0);
            }
        }
    }

    @Test
    public void followsAValueAcrossAssignmentsAndPreservesCompetingReaders() {
        String code = """
                import java.util.*;
                class Report {
                    public void run(UserRepository users, boolean flag) {
                        List<User> first;
                        if (flag) { first = users.findAll(); } else { first = List.of(); }
                        send(first.size());
                        List<User> second = users.findAll();
                        send(second.size());
                        second = List.of(defaultUser);
                        send(second);
                        List<User> third = users.findAll();
                        if (flag) { send(third); }
                        send(third.isEmpty());
                        send(new ArrayList<>(users.findAll()).size());
                        send(Collections.unmodifiableList(users.findAll()).size());
                        send(new HashSet<>(users.findAll()).size());
                        List<User> replaced = users.findAll();
                        replaced = List.of();
                        send(replaced.size());
                    }
                }
                """;
        assertThat(RuleTests.lines(count, code)).containsExactly(5, 7, 14, 15);
    }

    @Test
    public void resolvesTheAdapterOfARepositoryPortByItsSignature() {
        String code = """
                import java.util.*;
                interface ItemRepository {
                    public List<Item> findAll();
                }
                interface PolicyRepository {
                    public List<Policy> findAll();
                    public List<Policy> findAll(Collection<Long> ids);
                }
                class Memory implements ItemRepository {
                    public final Map<Long, Item> cache = new HashMap<>();
                    public List<Item> findAll() { return new ArrayList<>(cache.values()); }
                }
                @Repository class Stored implements PolicyRepository {
                    public DataManager dataManager;
                    public List<Policy> findAll() { return dataManager.load(Policy.class).all().list(); }
                    public List<Policy> findAll(Collection<Long> ids) { return List.of(); }
                }
                class View {
                    public void open(ItemRepository items, PolicyRepository policies) {
                        items.findAll().stream().filter(Item::valid).toList();
                        policies.findAll().stream().filter(Policy::valid).toList();
                        policies.findAll(List.of(1L)).size();
                    }
                }
                """;
        assertThat(RuleTests.lines(all, code)).containsExactly(21);
        assertThat(RuleTests.lines(filter, code)).containsExactly(21);
        assertThat(RuleTests.lines(count, code)).isEmpty();
    }
}
