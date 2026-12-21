package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.ExecutorWithoutMdcRule;
import ru.akvine.zond.rules.logical.DeleteWithoutWhereRule;
import ru.akvine.zond.rules.logical.UpdateWithoutWhereRule;
import ru.akvine.zond.rules.performance.FindAllWithoutPagingRule;
import ru.akvine.zond.rules.performance.MissingBatchProcessingRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class DatabaseAndExecutorScopeTest {
    @Test
    public void periodicAndDecoratedExecutorsDoNotHideOtherWorkers() {
        String body = """
                class Workers {
                    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
                    private final ExecutorService worker = Executors.newFixedThreadPool(3);
                    private final ThreadPoolTaskExecutor spring = new ThreadPoolTaskExecutor();
                    public Workers() {
                        timer.scheduleWithFixedDelay(this::report, 1, 1, SECONDS);
                        spring.setTaskDecorator(new ContextDecorator());
                    }
                    public void start(Runnable task) {
                        MDC.put("id", current());
                        worker.submit(task);
                    }
                }
                """;
        assertThat(pools(body)).containsExactly(3);
        assertThat(pools(body.replace("worker.submit(task);", "worker.submit(task); timer.submit(task);")))
                .containsExactly(2, 3);
        assertThat(pools(body.replace("worker.submit(task);", "worker.submit(() -> { MDC.setContextMap(copy); task.run(); });")))
                .isEmpty();
    }

    @Test
    public void guardedShutdownDoesNotTurnAPeriodicTimerIntoARequestWorker() {
        String code = """
                class Timer {
                    private ScheduledExecutorService scheduler;
                    @PostConstruct public void init() {
                        scheduler = Executors.newScheduledThreadPool(1);
                        scheduler.scheduleWithFixedDelay(this::poll, 0, 10, SECONDS);
                    }
                    @PreDestroy public void stop() {
                        if (scheduler != null) {
                            scheduler.shutdownNow();
                        }
                    }
                }
                """;
        assertThat(pools(code)).isEmpty();
        assertThat(pools(code.replace("scheduler.shutdownNow();", "handOff(scheduler);"))).containsExactly(4);
    }

    @Test
    public void aTestOnlyNeedsPropagationWhenUsingItsOwnContext() {
        String body = """
                class ContractTest {
                    @Test public void parallel() {
                        ExecutorService workers = Executors.newFixedThreadPool(2);
                        workers.submit(task);
                    }
                }
                """;
        assertThat(pools(body)).isEmpty();
        assertThat(pools(body.replace("workers.submit(task);", "MDC.put(\"id\", id); workers.submit(task);")))
                .containsExactly(3);
    }

    private List<Integer> pools(String body) {
        return RuleTests.checkProject(new ExecutorWithoutMdcRule(), Map.of(
                "Workers.java", body,
                "Tracing.java", "class Tracing { public void fill() { MDC.put(\"id\", requestId); } }"))
                .stream().map(Violation::line).toList();
    }

    @Test
    public void isolatedJdbcTemplateDoesNotExcuseAnInjectedDatasourceInTheSameTest() {
        String code = """
                import org.springframework.jdbc.datasource.DriverManagerDataSource;
                import org.springframework.jdbc.core.JdbcTemplate;
                class DataTest {
                    private final DataSource source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID());
                    private final JdbcTemplate local = new JdbcTemplate(source);
                    JdbcTemplate other;
                    @Test public void update() {
                        local.update("UPDATE t SET x = 1");
                        other.update("UPDATE t SET x = 1");
                        local.update("DELETE FROM t");
                        other.update("DELETE FROM t");
                    }
                }
                """;
        assertThat(RuleTests.lines(new UpdateWithoutWhereRule(), code)).containsExactly(9);
        assertThat(RuleTests.lines(new DeleteWithoutWhereRule(), code)).containsExactly(11);
        assertThat(RuleTests.lines(new UpdateWithoutWhereRule(), code.replace("h2:mem:", "h2:file:")))
                .containsExactly(8, 9);
        assertThat(RuleTests.lines(new UpdateWithoutWhereRule(), code.replace("@Test ", ""))).containsExactly(8, 9);
    }

    @Test
    public void tracePreparedTestSourceThroughProxyAndCheckLargeUpdate() {
        String code = """
                import org.h2.jdbcx.JdbcDataSource;
                class DelegatingSource {
                    private final DataSource target;
                    public DelegatingSource(DataSource source) { this.target = source; }
                    public Connection getConnection() { return new Wrapped(target.getConnection()); }
                }
                class DataTest {
                    private DataSource source;
                    @BeforeEach public void prepare() {
                        JdbcDataSource local = new JdbcDataSource();
                        local.setURL("jdbc:h2:mem:data");
                        source = new DelegatingSource(local);
                    }
                    @Test public void update() {
                        try (Connection connection = source.getConnection();
                             Statement statement = connection.createStatement()) {
                            statement.executeLargeUpdate("UPDATE t SET x = 1");
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new UpdateWithoutWhereRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new UpdateWithoutWhereRule(), code.replace("target.getConnection()", "external.getConnection()")))
                .containsExactly(17);
        assertThat(RuleTests.lines(new UpdateWithoutWhereRule(), code.replace("h2:mem:", "h2:file:"))).containsExactly(17);
        assertThat(RuleTests.lines(new UpdateWithoutWhereRule(), code.replace("source = new", "local.setURL(other); source = new")))
                .containsExactly(17);
    }

    @Test
    public void onePreparedMultiRowInsertIsNotAnUpdatePerItem() {
        String code = """
                class Writer {
                    JdbcTemplate jdbcTemplate;
                    EntityManager entityManager;
                    public void save(List<Order> orders, int size) {
                        for (int i = 0; i < orders.size(); i += size) {
                            List<Order> chunk = orders.subList(i, Math.min(i + size, orders.size()));
                            jdbcTemplate.update(sql, ps -> {
                                for (Order order : chunk) {
                                    bind(ps, order);
                                }
                            });
                            jdbcTemplate.update(otherSql, i);
                            for (Order order : chunk) {
                                entityManager.merge(order);
                            }
                        }
                    }
                }
                """;
        List<Violation> reports = RuleTests.check(new MissingBatchProcessingRule(), code);
        assertThat(reports).extracting(Violation::line).containsExactly(12, 14);
        assertThat(reports.getLast().confidence()).isEqualTo(Confidence.SUSPICION);
        assertThat(reports.getLast().message()).contains("flush");
    }

    @Test
    public void inheritedFixtureAndRegularHelperAreDistinct() {
        String type = """
                class DataSetup extends BaseTest {
                    ItemRepository repository;
                    public Item sample() { return repository.findAll().get(0); }
                }
                """;
        Path testFile = Path.of("src/test/java/example/DataSetup.java");
        assertThat(RuleTests.check(new FindAllWithoutPagingRule(), testFile, type
                + "class BaseTest { @Test public void exercise() {} }")).isEmpty();
        assertThat(RuleTests.check(new FindAllWithoutPagingRule(), testFile, type + "class BaseTest {}")).hasSize(1);
    }
}
