package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.logical.ClosedHibernateSessionRule;
import ru.akvine.zond.rules.logical.InvalidEntityStateRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class PersistenceTraversalPrecisionTest {
    private AnalysisRun inspect(String source, int expected) {
        ScanContext context = EnterpriseSamples.sample(source);
        AnalysisRun run = new AnalysisRun(context.sources(), new MethodStore(Path.of("."), null, 64), 64, false);
        assertThat(new InvalidEntityStateRule().checkContext(context)).hasSize(expected);
        return run;
    }

    @Test
    public void repeatedDtoCallsLeaveRoomForLaterPersistenceOperation() {
        String program = """
                class Order {}
                class Dto {
                    String text;
                    String getText() { return text; }
                    void setText(String value) { this.text = value; }
                }
                class Store {
                    EntityManager em;
                    void apply(Dto dto) {
                        Order order = em.find(Order.class, 1);
                        em.detach(order);
                        %s
                        forward(order);
                    }
                    void forward(Order entity) { reload(entity); }
                    void reload(Order entity) { em.refresh(entity); }
                }
                """.formatted("dto.setText(dto.getText());\n".repeat(80));
        assertThat(inspect(program, 1).partial()).isFalse();
        assertThat(inspect(program.replace("em.detach(order);", ""), 0).partial()).isFalse();
    }

    @Test
    public void temporaryObjectsInScalarCalculationsCannotCrowdOutEntityAccess() {
        String code = """
                class Order {}
                class Store {
                    int calculate() { Order tmp = new Order(); return 1; }
                    byte[] pack() { Order tmp = new Order(); return new byte[calculate()]; }
                    void work(EntityManager em) {
                        %s
                        check(em);
                    }
                    void check(EntityManager em) { em.refresh(new Order()); }
                }
                """.formatted("pack();".repeat(75));
        assertThat(inspect(code, 1).partial()).isFalse();
    }

    @Test
    public void primitiveBufferWritesDoNotHideLaterEntityAccess() {
        String program = """
                class Order {}
                class Buffer {
                    byte[] data;
                    int count;
                    void put() { data = new byte[32]; this.count = 1; }
                }
                class Store {
                    byte[] encode() { Buffer buffer = new Buffer(); buffer.put(); return buffer.data; }
                    void send(EntityManager em) { %s check(em); }
                    void check(EntityManager em) { em.refresh(new Order()); }
                }
                """.formatted("encode();".repeat(75));
        assertThat(inspect(program, 1).partial()).isFalse();
    }

    @Test
    public void optionalFailureInVoidWriterDoesNotMakeEveryEncodingAThrow() {
        String program = """
                class Order {}
                class Buffer {
                    void write(boolean invalid) {
                        try {
                            if (invalid) { throw new IllegalArgumentException(); }
                        } catch (RuntimeException error) { throw new IllegalStateException(error); }
                    }
                }
                class Store {
                    byte[] pack(boolean invalid) {
                        Buffer buffer = new Buffer();
                        buffer.write(invalid);
                        return new byte[1];
                    }
                    void apply(EntityManager em, boolean invalid) {
                        %s
                        check(em);
                    }
                    void check(EntityManager em) { em.refresh(new Order()); }
                }
                """.formatted("pack(invalid);".repeat(75));
        assertThat(inspect(program, 1).partial()).isFalse();
    }

    @Test
    public void unconditionalThrowInVoidHelperStillStopsThePath() {
        String program = """
                class Order {}
                class Store {
                    void stop(boolean denied) {
                        if (denied) { throw new SecurityException(); }
                        else { throw new IllegalArgumentException(); }
                    }
                    void apply(EntityManager em, boolean denied) {
                        Order order = new Order();
                        stop(denied);
                        em.refresh(order);
                    }
                }
                """;
        assertThat(inspect(program, 0).partial()).isFalse();
    }

    @Test
    public void primitiveResultDoesNotMaskChangesToAnEntityInAHelper() {
        String code = """
                class Order {}
                class Store {
                    Order saved;
                    int prepare() { store(); return 1; }
                    void store() { this.saved = new Order(); }
                    void work(EntityManager em) {
                        int ignored = prepare();
                        em.refresh(saved);
                    }
                }
                """;
        assertThat(inspect(code, 1).partial()).isFalse();
        assertThat(inspect(code.replace("em.refresh(saved);", "em.persist(saved); em.refresh(saved);"), 0)
                .partial()).isFalse();
    }

    @Test
    public void factoriesAliasesAndFieldsStillCarryObjectIdentity() {
        String program = """
                class Order {}
                class Store {
                    Order saved;
                    Order create() { return new Order(); }
                    Order alias(Order input) { return input; }
                    void remember(Order input) { this.saved = input; }
                    Order read() { return saved; }
                    void apply(EntityManager em) {
                        remember(alias(create()));
                        em.refresh(read());
                    }
                }
                """;
        assertThat(inspect(program, 1).partial()).isFalse();
        assertThat(inspect(program.replace("em.refresh(read());", "em.persist(read()); em.refresh(read());"), 0)
                .partial()).isFalse();
    }

    @Test
    public void realPersistenceWorkStillReportsExhaustedBudget() {
        String program = """
                class Store {
                    EntityManager em;
                    void apply() { %s }
                    void flushChanges() { em.flush(); }
                }
                """.formatted("flushChanges();\n".repeat(70));
        assertThat(inspect(program, 0).coverage().summary())
                .anyMatch(line -> line.contains("Лимит переходов JPA"));
    }

    @Test
    public void unrelatedOverloadsAndTemporaryMapKeysDoNotConsumePersistenceBudget() {
        String program = """
                class Order {}
                class Catalog {
                    java.util.Map<Key, Object> values;
                    Object lookup() { return values.get(new Key()); }
                    void update() {
                        externalLock().lock();
                        counters().merge("count", 1, Integer::sum);
                        matcher().find();
                    }
                }
                class Store {
                    void run(Catalog catalog, EntityManager em) {
                        %s
                        Order order = em.find(Order.class, 1);
                        em.detach(order);
                        lock(em, order);
                    }
                    void lock(EntityManager em, Order order) { em.lock(order, LockModeType.READ); }
                }
                """.formatted("catalog.lookup(); catalog.update();\n".repeat(70));
        assertThat(inspect(program, 1).partial()).isFalse();
    }

    @Test
    public void sharedIndexDoesNotCaptureTheFirstOpenInViewSetting() {
        ScanContext defaults = EnterpriseSamples.sample("""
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
                """);
        ConfigFile settings = new ConfigFile(Path.of("application.properties"),
                List.of(new ConfigProperty("spring.jpa.open-in-view", "false", 1)));
        ScanContext explicit = new ScanContext(defaults.root(), defaults.sources(), List.of(settings), List.of());
        AnalysisRun run = new AnalysisRun(defaults.sources(), new MethodStore(Path.of("."), null, 64), 64, false);
        ClosedHibernateSessionRule rule = new ClosedHibernateSessionRule();
        assertThat(new InvalidEntityStateRule().checkContext(defaults)).isEmpty();
        assertThat(rule.checkContext(defaults)).isEmpty();
        assertThat(rule.checkContext(explicit)).hasSize(1);
        assertThat(rule.checkContext(defaults)).isEmpty();
        assertThat(run.partial()).isFalse();
    }
}
