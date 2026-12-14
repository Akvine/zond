package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.TransactionalWithAsyncRule;
import ru.akvine.zond.rules.logical.WriteInReadOnlyTransactionRule;
import ru.akvine.zond.rules.performance.BatchOutsideTransactionRule;
import ru.akvine.zond.rules.resources.TransactionalFileIoRule;
import ru.akvine.zond.rules.resources.TransactionalHttpCallRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class TransactionBoundaryPrecisionTest {
    @Test
    public void onlySynchronousOperationsUseTheOuterTransaction() {
        String code = """
                class Orders {
                    OrderRepository orders;
                    ExecutorService pool;
                    TransactionTemplate tx;
                    @Transactional(readOnly = true) void list() {
                        pool.submit(() -> orders.save(order));
                        Runnable later = () -> orders.delete(order);
                        pool.execute(later);
                        CompletableFuture.runAsync(() -> send());
                        new Thread(() -> restTemplate.getForObject(url, String.class)).start();
                        register();
                        items.forEach(item -> orders.save(item));
                        tx.execute(status -> restTemplate.getForObject(url, String.class));
                        tx.executeWithoutResult(status -> orders.save(order));
                    }
                    void register() {
                        registrar.addCronTask(() -> send(), cron);
                        pool.execute(() -> orders.save(order));
                    }
                    void send() { restTemplate.getForObject(url, String.class); }
                }
                """;
        assertThat(RuleTests.lines(new WriteInReadOnlyTransactionRule(), code)).containsExactly(12, 14);
        assertThat(RuleTests.lines(new TransactionalHttpCallRule(), code)).containsExactly(13);
        assertThat(RuleTests.lines(new TransactionalWithAsyncRule(), code))
                .contains(6, 9).doesNotContain(13, 14);
    }

    @Test
    public void suspendedTransactionsAndStaticMethodsAreNotTransactionalEntries() {
        String code = """
                class Service {
                    OrderRepository orders;
                    @Transactional(propagation = Propagation.NOT_SUPPORTED, readOnly = true)
                    void suspend() {
                        orders.delete(order);
                        Files.writeString(path, data);
                    }
                    @Transactional(Transactional.TxType.NEVER)
                    void forbid() { Files.writeString(path, data); }
                    @Transactional static void utility() { Files.writeString(path, data); }
                    @Transactional void regular() {
                        Files.writeString(path, data);
                        other.suspend();
                    }
                    Service other;
                }
                """;
        assertThat(RuleTests.lines(new TransactionalFileIoRule(), code)).containsExactly(12);
        assertThat(RuleTests.lines(new WriteInReadOnlyTransactionRule(), code)).isEmpty();
    }

    @Test
    public void proxyBoundariesApplyToTheCallSiteAndNotToSelfInvocation() {
        String code = """
                class Audit {
                    OrderRepository orders;
                    Audit proxy;
                    @Transactional(readOnly = true) void report() {
                        proxy.record();
                        this.record();
                        proxy.updateAudit();
                        this.updateAudit();
                        proxy.nested();
                        forward();
                    }
                    @Transactional(propagation = Propagation.REQUIRES_NEW)
                    public void record() { orders.save(order); }
                    @Async public void updateAudit() { orders.save(order); }
                    @Transactional(propagation = Propagation.NESTED)
                    public void nested() { orders.save(order); }
                    void forward() { proxy.updateAudit(); record(); }
                }
                """;
        assertThat(RuleTests.lines(new WriteInReadOnlyTransactionRule(), code)).containsExactly(6, 8, 9, 10);
    }

    @Test
    public void classAndInterfaceAnnotationsApplyAcrossBeans() {
        String code = """
                @Async class Queue {
                    OrderRepository orders;
                    public void send() { orders.save(order); restTemplate.getForObject(url, String.class); }
                }
                interface Writer {
                    @Transactional(propagation = Propagation.REQUIRES_NEW) void record();
                }
                class Audit implements Writer {
                    OrderRepository orders;
                    public void record() { orders.save(order); }
                }
                class Service {
                    @Transactional(readOnly = true)
                    void list(Queue queue, Writer writer) {
                        queue.send();
                        writer.record();
                    }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalHttpCallRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new WriteInReadOnlyTransactionRule(), code)).isEmpty();
    }

    @Test
    public void typedParametersAreRecognizedAndUnrelatedLocalsDoNotHideAField() {
        String code = """
                class Orders {
                    OrderRepository orders;
                    @Transactional(readOnly = true) void list(OrderRepository storage, EntityManager em) {
                        storage.save(order);
                        em.persist(order);
                        OrderRepository alias = orders;
                        alias.delete(order);
                        items.forEach(orders -> orders.remove(0));
                        orders.save(order);
                        List<String> buffer = new ArrayList<>();
                        buffer.remove(0);
                    }
                }
                """;
        assertThat(RuleTests.lines(new WriteInReadOnlyTransactionRule(), code)).containsExactly(4, 5, 7, 9);
    }

    @Test
    public void callerTraversalDistinguishesPoolTasksAndSharedSynchronousPaths(@TempDir Path dir) {
        String code = """
                class Batch {
                    JdbcTemplate jdbc;
                    TransactionTemplate tx;
                    ExecutorService pool;
                    @Transactional void start() {
                        dispatch();
                        pool.submit(() -> writeLater());
                        pool.submit(() -> jdbc.batchUpdate(sql, args));
                        pool.submit(() -> tx.executeWithoutResult(s -> jdbc.batchUpdate(sql, args)));
                        tx.executeWithoutResult(s -> pool.submit(() -> jdbc.batchUpdate(sql, args)));
                    }
                    void dispatch() { left(); right(); }
                    void left() { writeNow(); }
                    void right() { writeNow(); }
                    void writeNow() { jdbc.batchUpdate(sql, args); }
                    void writeLater() { jdbc.batchUpdate(sql, args); }
                }
                """;
        assertThat(new ProjectFixture(dir).source("Batch.java", code).check(new BatchOutsideTransactionRule()))
                .extracting(Violation::line).containsExactly(8, 10, 16);
    }
}
