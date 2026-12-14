package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ClosedHibernateSessionRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class PersistenceBoundariesPrecisionTest {
    public List<Integer> lines(String source) {
        List<SourceFile> sources = RuleTests.project(Map.of("Client.java", source));
        ConfigFile settings = new ConfigFile(Path.of("application.properties"),
                List.of(new ConfigProperty("spring.jpa.open-in-view", "false", 1)));
        ScanContext context = new ScanContext(Path.of("."), sources, List.of(settings), List.of());
        return new ClosedHibernateSessionRule().checkContext(context).stream().map(Violation::line).toList();
    }

    @Test
    public void explicitManagersSeparateTransactionsEvenThroughAHelper() {
        String source = """
                @Entity class Order { @OneToMany List<Item> items; }
                @Repository class Store {
                    @PersistenceContext EntityManager em;
                    @Transactional(transactionManager="orders") public Order fetch() { return em.find(Order.class, 1); }
                }
                @Service class Client {
                    @Autowired Store store;
                    private Order helper() { return store.fetch(); }
                    @Transactional("audit") public int foreign() { return helper().getItems().size(); }
                    @Transactional("orders") public int local() { return helper().getItems().size(); }
                }
                """;
        assertThat(lines(source)).containsExactly(9);
        assertThat(lines(source.replace("\"audit\"", "\"orders\""))).isEmpty();
        assertThat(lines(source + """
                @Configuration class Managers {
                    @Bean(name={"audit","orders"})
                    public PlatformTransactionManager shared() { return null; }
                }
                """)).isEmpty();
    }

    @Test
    public void passingAnOuterEntityThroughRequiresNewDoesNotDetachIt() {
        String source = """
                @Entity class Order { @OneToMany List<Item> items; }
                @Repository class Store {
                    @PersistenceContext EntityManager em;
                    @Transactional(propagation=Propagation.REQUIRES_NEW)
                    public Order choose(Order input) { return input; }
                }
                @Service class Client {
                    @Autowired Store store;
                    @PersistenceContext EntityManager em;
                    @Transactional public int load() {
                        Order existing = em.find(Order.class, 2);
                        return store.choose(existing).getItems().size();
                    }
                }
                """;
        assertThat(lines(source)).isEmpty();
        assertThat(lines(source.replace("return input;", "return em.find(Order.class, 3);"))).containsExactly(12);
    }

    @Test
    public void explicitRepositoryPropagationAffectsLazyCollections() {
        String source = """
                @Entity class Order { @OneToMany List<Item> items; }
                interface Repo extends JpaRepository<Order, Long> {
                    @Transactional(propagation=Propagation.REQUIRES_NEW) Optional<Order> findById(long key);
                }
                @Service class Client {
                    @Autowired Repo repo;
                    @Transactional public int read() {
                        Order order = repo.findById(1).orElseThrow();
                        return order.getItems().size();
                    }
                }
                """;
        assertThat(lines(source)).containsExactly(9);
        assertThat(lines(source.replace("REQUIRES_NEW", "NOT_SUPPORTED"))).containsExactly(9);
        assertThat(lines(source.replace("REQUIRES_NEW", "NESTED"))).isEmpty();
        assertThat(lines(source.replace("REQUIRES_NEW", "REQUIRED"))).isEmpty();
        assertThat(lines(source.replace("@Transactional(propagation", "@EntityGraph(attributePaths=\"items\") @Transactional(propagation")))
                .isEmpty();
    }

    @Test
    public void simpleDelegatesKeepTheInnerTransactionBoundary() {
        String source = """
                @Entity class Order { @OneToMany List<Item> items; }
                @Repository class Store {
                    @PersistenceContext EntityManager em;
                    @Transactional public Order fetch() { return em.find(Order.class, 1); }
                }
                @Service class Client {
                    @Autowired Store store;
                    private Order a() { return store.fetch(); }
                    private Order b() { return a(); }
                    private Order c() { return b(); }
                    private Order d() { return c(); }
                    private Order e() { return d(); }
                    private Order f() { return e(); }
                    private Order g() { return f(); }
                    public int read() { return g().getItems().size(); }
                }
                """;
        assertThat(lines(source)).containsExactly(15);
        assertThat(lines(source.replace("public int read", "@Transactional public int read"))).isEmpty();
    }
}
