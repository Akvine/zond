package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.MultipleWritesWithoutTransactionRule;
import ru.akvine.zond.rules.performance.ConnectionBypassesTransactionRule;
import ru.akvine.zond.rules.resources.TransactionalBlockingWaitRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class TransactionSitePrecisionTest {
    @Test
    public void aTestOnlyAwareProxyDoesNotMaskProductionConnectionAcquisition() {
        Map<String, String> sources = Map.of(
                "src/main/java/Orders.java", """
                        class Orders {
                            private DataSource dataSource;
                            private TransactionTemplate tx;
                            public void load() {
                                tx.executeWithoutResult(status -> dataSource.getConnection());
                                tx.setPropagationBehavior(PROPAGATION_NOT_SUPPORTED);
                                tx.executeWithoutResult(status -> dataSource.getConnection());
                            }
                            @Transactional(propagation=Propagation.SUPPORTS)
                            public void conditional() { dataSource.getConnection(); }
                        }
                        """,
                "src/test/java/TestConfig.java", """
                        @TestConfiguration class TestConfig {
                            public DataSource proxy(DataSource target) { return new TransactionAwareDataSourceProxy(target); }
                        }
                        """);
        assertThat(RuleTests.checkProject(new ConnectionBypassesTransactionRule(), sources))
                .extracting(Violation::line).containsExactly(5);
    }

    @Test
    public void manualCommitAndSuspensionSeparateTransactionalAndUnprotectedWrites() {
        String source = """
                @Service class Orders {
                    TransactionTemplate tx;
                    public void protectedWrites(Connection connection) {
                        connection.setAutoCommit(false);
                        orderRepository.save(order);
                        auditRepository.save(order);
                        connection.commit();
                    }
                    public void unprotectedWrites(Connection connection) {
                        connection.setAutoCommit(false);
                        connection.commit();
                        orderRepository.save(order);
                        auditRepository.save(order);
                    }
                    @Transactional public void suspended() {
                        tx.setPropagationBehavior(PROPAGATION_NOT_SUPPORTED);
                        tx.executeWithoutResult(status -> {
                            orderRepository.save(order);
                            auditRepository.save(order);
                        });
                    }
                    public void callback() {
                        tx.executeWithoutResult(status -> {
                            orderRepository.save(order);
                            auditRepository.save(order);
                        });
                    }
                }
                """;
        assertThat(RuleTests.lines(new MultipleWritesWithoutTransactionRule(), source)).containsExactly(9, 15);
    }

    @Test
    public void repeatedSleepAndConditionalFutureWaitAreIndependentOperations() {
        String body = """
                class Service {
                    @Transactional public void run(Future<Integer> work, Future<Integer> other, boolean flag) throws Exception {
                        Thread.sleep(100);
                        Thread.sleep(100);
                        if (flag) {
                            work.get();
                        }
                        work.get();
                        work.get();
                        if (other.isDone()) {
                            other.get();
                        }
                    }
                }
                """;
        List<Violation> findings = RuleTests.checkProject(new TransactionalBlockingWaitRule(), Map.of("Work.java", body));
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(3, 4, 6, 8);
    }

    @Test
    public void aTestMustReleaseTheSameLatchToExplainTheWaitAsCoordination() {
        String test = """
                class LockTest {
                    TransactionTemplate tx;
                    @Test public void run() {
                        CountDownLatch gate = new CountDownLatch(1);
                        CountDownLatch other = new CountDownLatch(1);
                        try {
                            tx.executeWithoutResult(status -> waitFor(gate));
                            tx.executeWithoutResult(status -> waitFor(other));
                        } finally {
                            gate.countDown();
                        }
                    }
                    private void waitFor(CountDownLatch latch) { latch.await(); }
                }
                """;
        List<Violation> findings = RuleTests.checkProject(new TransactionalBlockingWaitRule(),
                Map.of("src/test/java/LockTest.java", test));
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(7, 8);
        assertThat(findings).filteredOn(item -> item.confidence() == Confidence.SUSPICION).singleElement()
                .satisfies(item -> {
                    assertThat(item.line()).isEqualTo(7);
                    assertThat(item.message()).contains("countDown");
                });
    }
}
