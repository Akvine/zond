package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class DatabaseLoopContextPrecisionTest {
    private List<Integer> lines(String source) {
        return RuleTests.checkProject(new RepositoryCallInLoopRule(), Map.of("Example.java", source))
                .stream().map(Violation::line).toList();
    }

    @Test
    public void fixedContractCasesDoNotHideDynamicFixturesOrNestedLoops() {
        String body = """
                import java.util.*;
                class ContractTest {
                    CustomerRepository repository;
                    List<String> customers;
                    private Map<String, String> examples() {
                        Map<String, String> cases = new LinkedHashMap<>();
                        cases.put("first", "a");
                        cases.put("second", "b");
                        return cases;
                    }
                    private List<String> dynamic() {
                        List<String> result = new ArrayList<>();
                        customers.forEach(customer -> result.add(customer));
                        return result;
                    }
                    @Test public void exercise() {
                        examples().forEach((name, value) -> repository.findById(value));
                        dynamic().forEach(value -> repository.findById(value));
                        examples().forEach((name, value) -> {
                            customers.forEach(customer -> repository.findById(customer));
                        });
                    }
                }
                """;
        assertThat(lines(body)).containsExactly(18, 20);
        assertThat(lines(body.replace("cases.put(\"second\", \"b\");", "populate(cases);")))
                .containsExactly(17, 18, 20);
    }

    @Test
    public void batchMustBeTheArgumentAndHaveMoreThanOneElement() {
        String body = """
                import com.google.common.collect.Lists;
                import java.util.*;
                class Reader {
                    private static final int SIZE = 1_000;
                    OrderRepository orders;
                    public void fetch(List<Long> ids) {
                        List<List<Long>> batches = Lists.partition(ids, SIZE);
                        batches.forEach(batch -> orders.findAllById(batch));
                        batches.forEach(batch -> orders.findById(batch.get(0)));
                        Lists.partition(ids, 1).forEach(batch -> orders.findAllById(batch));
                        for (List<Long> batch : batches) {
                            orders.findAllById(batch);
                            for (Long id : batch) {
                                orders.findById(id);
                            }
                        }
                        Lists.partition(ids, 50).forEach(orders::findAllById);
                    }
                }
                """;
        assertThat(lines(body)).containsExactlyInAnyOrder(9, 10, 14);
        assertThat(lines(body.replace("com.google.common.collect.Lists", "example.Lists")))
                .containsExactlyInAnyOrder(8, 9, 10, 12, 14, 17);
    }

    @Test
    public void aRepositoryCanBeBackedByALocalMapOrByAnInjectedDependency() {
        String body = """
                import java.util.*;
                import java.util.stream.Collectors;
                class ItemRepository {
                    private final Map<String, String> values;
                    public ItemRepository(List<String> items) {
                        this.values = items.stream().collect(Collectors.toMap(item -> item, item -> item));
                    }
                    public String find(String name) {
                        Objects.requireNonNull(name);
                        return values.getOrDefault(name, "default");
                    }
                    public void save(String name) {
                        values.putIfAbsent(name, name);
                    }
                }
                class Screen {
                    ItemRepository repository;
                    public void render(List<String> items) {
                        for (String item : items) {
                            repository.find(item);
                            repository.save(item);
                        }
                    }
                }
                """;
        assertThat(lines(body)).isEmpty();
        assertThat(lines(body.replace("items.stream().collect(Collectors.toMap(item -> item, item -> item))",
                "unresolvedStore()"))).containsExactly(20, 21);
        assertThat(lines(body.replace("values.putIfAbsent(name, name);", "jdbc.update(\"insert into t values (?)\", name);")
                .replace("class ItemRepository {", "class ItemRepository { JdbcTemplate jdbc;"))).containsExactly(21);
    }

    @Test
    public void jmixEntityFactoryAndDatabaseWriteInTheSameMethodAreDistinguished() {
        String body = """
                import io.jmix.core.DataManager;
                class ItemRepository {
                    DataManager dataManager;
                    public Item createItem() {
                        return dataManager.create(Item.class);
                    }
                    public Item save(Item item) {
                        return dataManager.save(item);
                    }
                }
                class Screen {
                    ItemRepository repository;
                    public void render(List<Item> items) {
                        for (Item item : items) {
                            repository.createItem();
                            repository.save(item);
                        }
                    }
                }
                """;
        assertThat(lines(body)).containsExactly(16);
        assertThat(lines(body.replace("io.jmix.core.DataManager", "custom.DataManager"))).containsExactly(15, 16);
    }

    @Test
    public void qualifiedFactoryFollowsPostConstructAndRejectsAnUnknownBean() {
        String body = """
                import org.springframework.beans.factory.ObjectProvider;
                @Component("user") class Handler {
                    private final String key;
                    public Handler(String key) { this.key = key; }
                    @PostConstruct public void init() { key.trim(); }
                }
                class ItemRepository {
                    private final ObjectProvider<Handler> handlers;
                    public ItemRepository(@Qualifier("user") ObjectProvider<Handler> handlers) {
                        this.handlers = handlers;
                    }
                    public Handler create(String key) { return handlers.getObject(key); }
                }
                class Screen {
                    ItemRepository repository;
                    public void render(List<String> items) {
                        for (String item : items) {
                            repository.create(item);
                        }
                    }
                }
                """;
        assertThat(lines(body)).isEmpty();
        assertThat(lines(body.replace("key.trim();", "jdbc.update(\"update t set x = ?\", key);")
                .replace("class Handler {", "class Handler { static JdbcTemplate jdbc;"))).containsExactly(18);
        assertThat(lines(body.replace("@Qualifier(\"user\")", "@Qualifier(\"other\")"))).containsExactly(18);
        assertThat(lines(body.replace("this.key = key;", "this.key = key; register(key);"))).containsExactly(18);
    }
}
