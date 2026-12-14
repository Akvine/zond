package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.logical.*;

import java.nio.file.Path;
import java.util.List;

class PersistenceModelTest {
    @Test public void repositoryHelperKeepsTheCallingTransactionAcrossMixedCallers() {
        String code="""
                @Entity class Order { @OneToMany List<Item> items; }
                interface Repo extends JpaRepository<Order,Long> { Optional<Order> findById(long key); }
                @Service class Store {
                    Repo repo;
                    private Order lookup(){ return repo.findById(1).orElseThrow(); }
                    public Order outside(){ return lookup(); }
                    public int read(){ Order o=lookup(); return o.getItems().size(); }
                }
                @Service class Facade {
                    Store store;
                    @Transactional public int load(){ return store.read(); }
                }
                @@application.properties
                spring.jpa.open-in-view=false
                """;
        EnterpriseSamples.verify(new ClosedHibernateSessionRule(),code.replace("@Transactional ",""),code);
        EnterpriseSamples.verify(new ClosedHibernateSessionRule(),
                code.replace("public int read", "@Transactional(propagation=Propagation.NOT_SUPPORTED) public int read"),code);
    }

    @Test
    public void springTransactionEndRequiresEvidenceAndRespectsOuterScope() {
        String code = """
                class Order { @OneToMany List<Item> items; }
                @Repository class Repo {
                    @PersistenceContext EntityManager em;
                    @Transactional public Order fetch() { return em.find(Order.class, 1); }
                    @Transactional(propagation=Propagation.REQUIRES_NEW)
                    public Order separate() { return em.find(Order.class, 2); }
                }
                @Service class Client {
                    @Autowired Repo repo;
                    int bad() { return repo.fetch().getItems().size(); }
                    @Transactional public int safe() { return repo.fetch().getItems().size(); }
                    @Transactional public int separate() { return repo.separate().getItems().size(); }
                }
                """;
        ClosedHibernateSessionRule rule = new ClosedHibernateSessionRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        ConfigFile settings = new ConfigFile(Path.of("application.properties"),
                List.of(new ConfigProperty("spring.jpa.open-in-view", "false", 1)), java.util.Set.of());
        SourceFile source = RuleTests.parse(Path.of("Client.java"), code);
        assertThat(rule.checkContext(new ScanContext(Path.of("."),List.of(source),List.of(settings),List.of())))
                .extracting(v -> v.line()).containsExactlyInAnyOrder(10,12);
        SourceFile extended = RuleTests.parse(Path.of("Client.java"),
                code.replace("@PersistenceContext", "@PersistenceContext(type=PersistenceContextType.EXTENDED)"));
        assertThat(rule.checkContext(new ScanContext(Path.of("."),List.of(extended),List.of(settings),List.of()))).isEmpty();
    }

    @Test
    public void lazyRelationCanEscapeAsCollection() {
        String code = """
                class Order { @OneToMany List<Item> items; }
                class Repo {
                    List<Item> read(Session s) {
                        Order o=s.find(Order.class, 1);
                        var items=o.getItems();
                        s.close();
                        return items;
                    }
                    int use(Session s) { return 1 + read(s).size(); }
                }
                """;
        ClosedHibernateSessionRule rule = new ClosedHibernateSessionRule();
        assertThat(RuleTests.lines(rule,code)).containsExactly(9);
        assertThat(RuleTests.lines(rule,code.replace("s.close()", "Hibernate.initialize(items); s.close()"))).isEmpty();
    }

    @Test
    public void followsSessionsEntitiesAndInitializationAcrossMethods() {
        String code = """
                class Order { @OneToMany List<Item> items; }
                class Repo {
                    SessionFactory factory;
                    Order load() {
                        try (Session session = factory.openSession()) {
                            return session.find(Order.class, 1);
                        }
                    }
                    void init(Order order) { Hibernate.initialize(order.getItems()); }
                    void end(Session s) { s.close(); }
                    void detach(EntityManager m, Order o) { m.detach(o); }
                }
                class Client {
                    Repo repo;
                    Order fetch() { return repo.load(); }
                    int bad() { return fetch().getItems().size(); }
                    void ok(Session s) {
                        Order o=s.find(Order.class, 1);
                        repo.init(o);
                        repo.end(s);
                        o.getItems().size();
                        s.flush();
                    }
                    void remove(EntityManager em) {
                        Order o=em.find(Order.class, 1);
                        repo.detach(em, o);
                        em.remove(o);
                    }
                }
                """;
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(),code)).containsExactlyInAnyOrder(16,22);
        assertThat(RuleTests.lines(new InvalidEntityStateRule(),code)).containsExactly(27);
    }

    @Test
    public void conditionalAndAmbiguousEffectsAreNotUnconditional() {
        String code = """
                interface Handler { void finish(Session s); }
                class One implements Handler { public void finish(Session s) { s.close(); } }
                class Two implements Handler { public void finish(Session s) {} }
                class Client {
                    void maybe(Session s, boolean keep) { if (keep) return; s.close(); }
                    void use(Session s, boolean keep, Handler handler) {
                        maybe(s, keep);
                        s.flush();
                        handler.finish(s);
                        s.flush();
                    }
                }
                """;
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(),code)).isEmpty();
    }

    @Test
    public void mergeReturnsADifferentManagedInstance() {
        assertThat(RuleTests.lines(new InvalidEntityStateRule(), """
                class A {
                    EntityManager em;
                    void use() {
                        Order order=em.find(Order.class,1); Order alias=order;
                        em.detach(alias);
                        Order managed=em.merge(order);
                        em.refresh(managed);
                        em.remove(order);
                        em.remove(managed);
                        em.merge(managed);
                    }
                    void other(boolean flag) {
                        Order o=new Order();
                        em.persist(o);
                        if (flag) em.clear();
                        em.refresh(o);
                    }
                    void detached() {
                        Order o=em.find(Order.class,1);
                        em.clear();
                        em.persist(o);
                    }
                }
                """)).containsExactly(8,10,21);
    }

    @Test
    public void sessionAliasesAndInitializedCollections() {
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(), """
                class Order { @OneToMany List<Item> items; }
                class A {
                    SessionFactory factory;
                    void bad(Session session) {
                        var alias=session;
                        Order o=session.find(Order.class,1);
                        alias.close();
                        session.flush();
                        o.getItems().size();
                    }
                    void ok(Session session) {
                        Order o=session.find(Order.class,1);
                        Hibernate.initialize(o.getItems());
                        session.close();
                        o.getItems().size();
                    }
                    void resource() {
                        Session s=factory.openSession();
                        try (s) { s.flush(); }
                        s.flush();
                    }
                    void proxy(Session s) {
                        Order o=s.getReference(Order.class,1);
                        s.clear();
                        o.getId();
                        o.getNumber();
                    }
                }
                """)).containsExactly(8,9,20,26);
    }

    @Test
    public void earlyReturnAndQualifiedField() {
        String code = """
                class A {
                    EntityManager em;
                    void one(boolean keep) {
                        var order=em.find(Order.class,1);
                        if(keep) return;
                        else this.em.detach(order);
                        em.remove(order);
                    }
                    void two(boolean close) {
                        if(close) { em.close(); return; }
                        em.flush();
                    }
                    void three(boolean close) {
                        if(close) em.close();
                        else return;
                        this.em.flush();
                    }
                }
                """;
        assertThat(RuleTests.lines(new InvalidEntityStateRule(),code)).containsExactly(7);
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(),code)).containsExactly(16);
    }
}
