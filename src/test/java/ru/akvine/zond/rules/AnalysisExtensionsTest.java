package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import ru.akvine.zond.rules.logical.*;
import ru.akvine.zond.rules.concurrency.*;
import ru.akvine.zond.models.*;

import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.RuleTests.lines;

class AnalysisExtensionsTest {
    @Test
    public void exactDecimals() {
        String code = """
                import java.math.*;
                class Money {
                    void run(BigDecimal x) {
                        var a = new BigDecimal("2.50");
                        a.setScale(0);
                        a.setScale(1);
                        a.setScale(0,RoundingMode.HALF_UP);
                        BigDecimal.ONE.divide(BigDecimal.valueOf(3));
                        BigDecimal.ONE.divide(BigDecimal.TEN);
                        a.divide(a.subtract(a),2,RoundingMode.DOWN);
                        x.divide(a);
                        new BigDecimal("1e999999999").setScale(1);
                        a.divide(BigDecimal.TEN,1,RoundingMode.UNNECESSARY);
                        x.divide(BigDecimal.valueOf(7));
                    }
                }
                """;
        assertThat(lines(new ExactDecimalArithmeticRule(),code)).containsExactly(5,8,10,13);
        assertThat(lines(new BigDecimalDivideRule(),code)).containsExactly(14);
    }

    @Test
    public void concreteDates() {
        assertThat(lines(new ReversedTimeIntervalRule(),"""
                class A {
                    void dates(LocalDate unknown) {
                        var start = LocalDate.of(2026,1,1);
                        start.datesUntil(start.minusDays(1));
                        start.datesUntil(start.plusDays(2));
                        start.datesUntil(start.minusDays(1), Period.ofDays(-1));
                        start.datesUntil(unknown);
                        start.datesUntil(LocalDate.parse("2025-12-31"));
                        HttpRequest.Builder b = HttpRequest.newBuilder();
                        var t = Instant.parse("2026-01-01T10:00:00Z");
                        b.timeout(Duration.between(t,t.minusSeconds(5)));
                        Duration.between(t,t.minusSeconds(5));
                    }
                }
                """)).containsExactly(4,8,11);
    }

    @Test
    public void contextFlowsAgainstSignalDirection() {
        assertThat(lines(new MissingReactorContextRule(),"""
                class A { void run() {
                    Mono.deferContextual(c -> c.get("key")).contextWrite(c -> c.delete("key"));
                    Flux.deferContextual(c -> c.get("key")).map(f).contextWrite(c -> Context.empty());
                    Mono.deferContextual(c -> c.get("key")).contextWrite(c -> c.delete("other"));
                    Mono.deferContextual(c -> c.get("key")).contextWrite(c -> c.put("key",1)).contextWrite(c -> Context.empty());
                    Mono.deferContextual(c -> c.getOrDefault("key",0)).contextWrite(c -> Context.empty());
                } }
                """)).containsExactly(2,3);
    }

    @Test
    public void deliveryOrderAndDeduplication() {
        String code = """
                class A {
                    Billing billing;
                    @KafkaListener void foo(Acknowledgment ack) { ack.acknowledge(); billing.charge(); }
                    @KafkaListener void bar(Acknowledgment ack) { billing.charge(); ack.acknowledge(); }
                    @RabbitListener void bad(Channel c) { billing.charge(); c.basicNack(1,false,true); }
                    @RabbitListener void safe(Channel c) { billing.charge(); c.basicNack(1,false,false); }
                    @Idempotent @KafkaListener void retry(Acknowledgment ack) { billing.charge(); ack.nack(delay); }
                    void other(Acknowledgment ack) { ack.acknowledge(); billing.charge(); }
                }
                """;
        assertThat(lines(new EarlyMessageAcknowledgementRule(),code)).containsExactly(3);
        assertThat(lines(new RedeliveryAfterWriteRule(),code)).containsExactly(5);
    }

    @Test
    public void eventCycleCrossesHelperAndStopsAtAsyncBoundary() {
        String code = """
                @Component class Events {
                    ApplicationEventPublisher publisher;
                    @EventListener void first(One e) { next(); }
                    void next() { publisher.publishEvent(new Two()); }
                    @EventListener void second(Two e) { publisher.publishEvent(new One()); }
                }
                """;
        RecursiveSpringEventRule rule = new RecursiveSpringEventRule();
        assertThat(lines(rule,code)).hasSize(1);
        assertThat(lines(rule,code.replace("void second","@Async void second"))).isEmpty();
        assertThat(lines(rule,code.replace("new One","new Three"))).isEmpty();
    }

    @Test
    public void independentManagerAndExplicitRollback() {
        String code = """
                @Service class Inner {
                    EntityManager em;
                    @Transactional("ledger") public void save() { em.persist(new Item()); }
                }
                @Service class Outer {
                    @Autowired Inner inner;
                    @Transactional("orders") public void failed() { inner.save(); throw new IllegalStateException(); }
                    @Transactional("ledger") public void same() { inner.save(); throw new IllegalStateException(); }
                    @Transactional(value="orders", noRollbackFor=IllegalStateException.class)
                    public void skipped() { inner.save(); throw new IllegalStateException(); }
                    @Transactional("orders") public void ok() { inner.save(); }
                }
                """;
        assertThat(lines(new IndependentTransactionCommitRule(),code)).containsExactly(7);
    }

    @Test
    public void waitGraphsRespectTimeoutsAndCapacity() {
        String code = """
                class Worker {
                    ExecutorService a = Executors.newSingleThreadExecutor();
                    ExecutorService b = Executors.newSingleThreadExecutor();
                    void start() {
                        a.submit(() -> b.submit(job).get());
                        b.submit(() -> a.submit(job).get());
                        a.submit(() -> run(a));
                    }
                    void run(ExecutorService pool) { pool.submit(job).get(); }
                }
                """;
        assertThat(lines(new ExecutorWaitCycleRule(),code)).hasSize(1);
        assertThat(lines(new ExecutorWaitCycleRule(),code.replace("a.submit(job).get()", "a.submit(job).get(1,unit)"))).isEmpty();
        assertThat(lines(new ExecutorWaitCycleRule(),code.replace("newSingleThreadExecutor()", "newFixedThreadPool(3)"))).isEmpty();
        assertThat(lines(new ExecutorSelfDeadlockRule(),code)).containsExactly(9);
    }

    @Test
    public void threeLocks() {
        String code = """
                class A {
                    final Object a=new Object(), b=new Object(), c=new Object();
                    void ab(){ synchronized(a) { synchronized(b) {} } }
                    void bc(){ synchronized(b) { synchronized(c) {} } }
                    void ca(){ synchronized(c) { synchronized(a) {} } }
                }
                """;
        assertThat(lines(new LockOrderInversionRule(),code)).hasSize(1);
        assertThat(lines(new LockOrderInversionRule(),code.replace("synchronized(c) { synchronized(a)", "synchronized(a) { synchronized(c)"))).isEmpty();
    }

    @Test
    public void pinningDependsOnDeploymentRuntime() {
        String code = """
                class A {
                    void go(){ Thread.startVirtualThread(() -> run()); }
                    void run(){ synchronized(this) { Thread.sleep(1000); } }
                }
                """;
        VirtualThreadPitfallRule rule = new VirtualThreadPitfallRule();
        ScanContext context = new ScanContext(Path.of("."),RuleTests.project(Map.of("A.java",code)),List.of(),List.of());
        assertThat(rule.checkContext(context)).hasSize(1);
        ReflectionTestUtils.setField(rule,"targetJava",24);
        assertThat(rule.checkContext(context)).isEmpty();
    }

    @Test
    public void entityGraphsAcrossRepositoryAndService() {
        String code = """
                @Entity @NamedEntityGraph(name="products",attributeNodes=@NamedAttributeNode("items"))
                class Order { @OneToMany List<Item> items; @OneToMany List<Audit> logs; }
                interface Repo extends JpaRepository<Order,Long> {
                    @EntityGraph("products") Optional<Order> findById(long key);
                    @Query("select o from Order o join fetch o.logs") Order findByCustomer(String name);
                }
                @Service class Store {
                    Repo repo;
                    @Transactional public Order read(){ return repo.findById(1).orElseThrow(); }
                    @Transactional public Order search(){ return repo.findByCustomer("A"); }
                }
                class Client {
                    Store store;
                    int good(){ return store.read().getItems().size(); }
                    int bad(){ return store.read().getLogs().size(); }
                    int good2(){ return store.search().getLogs().size(); }
                    int bad2(){ return store.search().getItems().size(); }
                }
                """;
        List<SourceFile> sources = RuleTests.project(Map.of("Order.java",code));
        ConfigFile settings = new ConfigFile(Path.of("application.properties"),
                List.of(new ConfigProperty("spring.jpa.open-in-view", "false", 1)), Set.of());
        ClosedHibernateSessionRule rule = new ClosedHibernateSessionRule();
        assertThat(rule.checkContext(new ScanContext(Path.of("."),sources,List.of(settings),List.of())))
                .extracting(Violation::line).containsExactlyInAnyOrder(15,17);
        assertThat(lines(rule,code)).isEmpty();
    }

    @Test
    public void validatedBodyAndValidationGroups() {
        String code = """
                class Payload { @Min(0) @Max(0) int n; @Max(value=0,groups=Group.class) @Min(0) int m; }
                @RestController class Endpoint {
                    @PostMapping public int bad(@Valid @RequestBody Payload body){ return 1/body.n; }
                    @PostMapping public int unknown(@RequestBody Payload body){ return 1/body.n; }
                    @PostMapping public int groups(@Valid @RequestBody Payload body){ return 1/body.m; }
                    @PostMapping public int result(@Valid @RequestBody Payload body,BindingResult r){ return 1/body.n; }
                }
                """;
        assertThat(lines(new DivisionByZeroRule(),code)).containsExactly(3);
    }
}
