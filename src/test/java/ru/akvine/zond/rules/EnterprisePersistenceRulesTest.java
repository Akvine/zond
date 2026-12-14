package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.concurrency.RequiresNewConnectionPoolExhaustionRule;
import ru.akvine.zond.rules.logical.BulkUpdateWithoutVersionRule;
import ru.akvine.zond.rules.logical.ConditionalUpdateResultIgnoredRule;
import ru.akvine.zond.rules.logical.DetachedEntityAfterMergeRule;
import ru.akvine.zond.rules.logical.EntityManagerClearBeforeFlushRule;
import ru.akvine.zond.rules.logical.EntityRefreshLosesChangesRule;
import ru.akvine.zond.rules.logical.InverseSideModificationRule;
import ru.akvine.zond.rules.logical.MultipleBagFetchRule;
import ru.akvine.zond.rules.logical.NonUniqueSingleResultRule;
import ru.akvine.zond.rules.logical.PaginationOverChangingDatasetRule;
import ru.akvine.zond.rules.logical.RetryInsideFailedTransactionRule;
import ru.akvine.zond.rules.logical.TransactionTimeoutExceededRule;
import ru.akvine.zond.rules.logical.TransactionalEventFallbackMismatchRule;
import ru.akvine.zond.rules.logical.UnexpectedRollbackOnlyRule;
import ru.akvine.zond.rules.logical.WriteAfterTransactionCommitRule;
import ru.akvine.zond.rules.logical.WrongTransactionManagerRule;
import ru.akvine.zond.rules.performance.EntityGraphCartesianProductRule;

import static ru.akvine.zond.rules.EnterpriseSamples.verify;

class EnterprisePersistenceRulesTest {
    @Test
    public void writeAfterTransactionCommit() {
        verify(new WriteAfterTransactionCommitRule(), """
                class Events { OrderRepository repo; @TransactionalEventListener public void paid(Event e){ repo.save(e); } }
                """, """
                class Events { OrderRepository repo; @TransactionalEventListener(phase=TransactionPhase.BEFORE_COMMIT) public void paid(Event e){ repo.save(e); } }
                """);
    }

    @Test
    public void requiresNewConnectionPoolExhaustion() {
        verify(new RequiresNewConnectionPoolExhaustionRule(), """
                class Outer { Inner worker; @Transactional public void run(){ worker.work(); } }
                class Inner { @Transactional(propagation=Propagation.REQUIRES_NEW) public void work(){} }
                @@application.properties
                spring.datasource.hikari.maximum-pool-size=1
                """, """
                class Outer { Inner worker; @Transactional public void run(){ worker.work(); } }
                class Inner { @Transactional(propagation=Propagation.REQUIRES_NEW) public void work(){} }
                @@application.properties
                spring.datasource.hikari.maximum-pool-size=4
                """);
    }

    @Test
    public void wrongTransactionManager() {
        verify(new WrongTransactionManagerRule(), """
                package orders; @EnableJpaRepositories(basePackages="orders", transactionManagerRef="ordersTx") class Config {}
                interface OrderRepository extends JpaRepository<Order, Long> {}
                class Service { OrderRepository repo; @Transactional("auditTx") public void save(Order o){ repo.save(o); } }
                """, """
                package orders; @EnableJpaRepositories(basePackages="orders", transactionManagerRef="ordersTx") class Config {}
                interface OrderRepository extends JpaRepository<Order, Long> {}
                class Service { OrderRepository repo; @Transactional("ordersTx") public void save(Order o){ repo.save(o); } }
                """);
    }

    @Test
    public void retryInsideFailedTransaction() {
        verify(new RetryInsideFailedTransactionRule(), """
                class S { RetryTemplate retry; @Transactional public void run(){ retry.execute(x -> { try { return save(); } catch(RuntimeException ex){ status.setRollbackOnly(); throw ex; } }); } }
                """, """
                class S { RetryTemplate retry; public void run(){ retry.execute(x -> { try { return save(); } catch(RuntimeException ex){ status.setRollbackOnly(); throw ex; } }); } }
                """);
    }

    @Test
    public void unexpectedRollbackOnly() {
        verify(new UnexpectedRollbackOnlyRule(), """
                class Outer { Inner worker; @Transactional public void run(){ try { worker.work(); } catch(RuntimeException e) { log(e); } } }
                class Inner { @Transactional public void work(){ throw new RuntimeException(); } }
                """, """
                class Outer { Inner worker; @Transactional public void run(){ try { worker.work(); } catch(RuntimeException e) { throw e; } } }
                class Inner { @Transactional public void work(){ throw new RuntimeException(); } }
                """);
    }

    @Test
    public void transactionTimeoutExceeded() {
        verify(new TransactionTimeoutExceededRule(), """
                class S { @Transactional(timeout=2) public void run(){ Thread.sleep(3000); } }
                """, """
                class S { @Transactional(timeout=2) public void run(){ Thread.sleep(1000); } }
                """);
    }

    @Test
    public void transactionalEventFallbackMismatch() {
        verify(new TransactionalEventFallbackMismatchRule(), """
                class Events { KafkaTemplate kafka; @TransactionalEventListener(fallbackExecution=true) public void paid(Event e){ kafka.send("paid",e); } }
                """, """
                class Events { KafkaTemplate kafka; @TransactionalEventListener(fallbackExecution=false) public void paid(Event e){ kafka.send("paid",e); } }
                """);
    }

    @Test
    public void detachedEntityAfterMerge() {
        verify(new DetachedEntityAfterMergeRule(), """
                class S { EntityManager em; void run(Order order){ var managed=em.merge(order); order.setStatus(PAID); } }
                """, """
                class S { EntityManager em; void run(Order order){ var managed=em.merge(order); managed.setStatus(PAID); } }
                """);
    }

    @Test
    public void inverseSideModification() {
        verify(new InverseSideModificationRule(), """
                @Entity class Parent { @OneToMany(mappedBy="parent") List<Child> children; }
                class S { void run(Parent p){ Child c=new Child(); p.getChildren().add(c); } }
                """, """
                @Entity class Parent { @OneToMany(mappedBy="parent") List<Child> children; }
                class S { void run(Parent p){ Child c=new Child(); c.setParent(p); p.getChildren().add(c); } }
                """);
    }

    @Test
    public void conditionalUpdateResultIgnored() {
        verify(new ConditionalUpdateResultIgnoredRule(), """
                class S { JdbcTemplate jdbc; void run(){ jdbc.update("update jobs set status=? where id=? and status=?"); } }
                """, """
                class S { JdbcTemplate jdbc; void run(){ int count=jdbc.update("update jobs set status=? where id=? and status=?"); } }
                """);
    }

    @Test
    public void paginationOverChangingDataset() {
        verify(new PaginationOverChangingDatasetRule(), """
                class Job { OrderRepository repo; void work(){ int page=0; while(true){ var orders=repo.findByStatus(NEW,PageRequest.of(page++,100)); orders.forEach(o -> o.setStatus(DONE)); repo.saveAll(orders); } } }
                """, """
                class Job { OrderRepository repo; void work(){ int page=0; while(true){ var orders=repo.findByStatus(NEW,PageRequest.of(0,100)); orders.forEach(o -> o.setStatus(DONE)); repo.saveAll(orders); } } }
                """);
    }

    @Test
    public void bulkUpdateWithoutVersion() {
        verify(new BulkUpdateWithoutVersionRule(), """
                @Entity class Book { @Version long version; } interface BookRepository extends JpaRepository<Book, Long> { @Modifying @Query("update Book b set b.count=0") int reset(); }
                """, """
                @Entity class Book { @Version long version; } interface BookRepository extends JpaRepository<Book, Long> { @Modifying @Query("update Book b set b.count=0,b.version=b.version+1") int reset(); }
                """);
    }

    @Test
    public void entityRefreshLosesChanges() {
        verify(new EntityRefreshLosesChangesRule(), """
                class S { EntityManager em; void run(){ Order order=em.find(Order.class,1); order.setName("test"); em.refresh(order); } }
                """, """
                class S { EntityManager em; void run(){ Order order=em.find(Order.class,1); order.setName("test"); em.flush(); em.refresh(order); } }
                """);
    }

    @Test
    public void entityManagerClearBeforeFlush() {
        verify(new EntityManagerClearBeforeFlushRule(), """
                class S { EntityManager em; void run(){ em.persist(order); em.clear(); } }
                """, """
                class S { EntityManager em; void run(){ em.persist(order); em.flush(); em.clear(); } }
                """);
    }

    @Test
    public void multipleBagFetch() {
        verify(new MultipleBagFetchRule(), """
                @Entity class Book { @OneToMany List<Item> items; @ManyToMany List<Tag> tags; }
                interface BookRepository extends JpaRepository<Book, Long> { @Query("select b from Book b join fetch b.items join fetch b.tags") List<Book> all(); }
                """, """
                @Entity class Book { @OneToMany List<Item> items; @ManyToMany List<Tag> tags; }
                interface BookRepository extends JpaRepository<Book, Long> { @Query("select b from Book b join fetch b.items ") List<Book> all(); }
                """);
    }

    @Test
    public void entityGraphCartesianProduct() {
        verify(new EntityGraphCartesianProductRule(), """
                @Entity class Book { @OneToMany List<Item> items; @ManyToMany List<Tag> tags; }
                interface BookRepository extends JpaRepository<Book, Long> { @EntityGraph(attributePaths={"items","tags"}) List<Book> all(); }
                """, """
                @Entity class Book { @OneToMany List<Item> items; @ManyToMany List<Tag> tags; }
                interface BookRepository extends JpaRepository<Book, Long> { @EntityGraph(attributePaths={"items"}) List<Book> all(); }
                """);
    }

    @Test
    public void nonUniqueSingleResult() {
        verify(new NonUniqueSingleResultRule(), """
                @Entity class Book { @Id Long id; String title; } interface BookRepository extends JpaRepository<Book,Long> { Optional<Book> findByTitle(String title); }
                @@V1.sql
                create table book (id bigint primary key, title varchar(40));
                """, """
                @Entity class Book { @Id Long id; String title; } interface BookRepository extends JpaRepository<Book,Long> { Optional<Book> findByTitle(String title); }
                @@V1.sql
                create table book (id bigint primary key, title varchar(40) unique);
                """);
    }
}
