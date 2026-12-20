package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ModifyingWithoutTransactionalRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.resources.TransactionalHttpCallRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class TransactionCallbackPrecisionTest {
    @Test
    public void templateAtExecutionSiteDeterminesTheScopeOfTheMethodReference() {
        String body = """
                class Sender {
                    TransactionTemplate tx;
                    RestTemplate http;
                    public void run() {
                        tx.execute(this::work);
                        tx.setPropagationBehavior(PROPAGATION_NOT_SUPPORTED);
                        tx.execute(this::work);
                        tx.setPropagationBehavior(PROPAGATION_SUPPORTS);
                        tx.execute(this::work);
                    }
                    private String work(TransactionStatus status) {
                        return http.getForObject("https://example.invalid", String.class);
                    }
                    @Transactional public void suspended() {
                        tx.setPropagationBehavior(PROPAGATION_NEVER);
                        tx.execute(this::work);
                    }
                }
                """;
        List<Violation> findings = RuleTests.checkProject(new TransactionalHttpCallRule(), Map.of("Sender.java", body));
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(5, 9);
        assertThat(findings).filteredOn(item -> item.confidence() == Confidence.SUSPICION)
                .extracting(Violation::line).containsExactly(9);
    }

    @Test
    public void stableLocalReferenceAndLambdaRunAtExecuteNotAtDeclaration() {
        String body = """
                class Sender {
                    TransactionTemplate tx;
                    RestTemplate http;
                    public void run() {
                        Consumer<TransactionStatus> first = this::work;
                        Consumer<TransactionStatus> second = status -> http.getForObject("second", String.class);
                        Consumer<TransactionStatus> suspended = status -> http.getForObject("ignored", String.class);
                        tx.executeWithoutResult(first);
                        tx.executeWithoutResult(second);
                        tx.setPropagationBehavior(PROPAGATION_NOT_SUPPORTED);
                        tx.executeWithoutResult(suspended);
                    }
                    private void work(TransactionStatus status) { http.getForObject("first", String.class); }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalHttpCallRule(), body)).containsExactlyInAnyOrder(6, 8);
    }

    @Test
    public void directAndTemplateInvocationsMustBothBeTransactionalForBulkChanges() {
        String body = """
                interface Orders {
                    @Modifying int saveState();
                    @Modifying int release();
                }
                class Updates {
                    TransactionTemplate tx;
                    Orders orders;
                    public void run() {
                        tx.executeWithoutResult(this::protectedWrite);
                        tx.executeWithoutResult(this::unprotectedWrite);
                        unprotectedWrite(null);
                    }
                    private void protectedWrite(TransactionStatus status) { orders.saveState(); }
                    private void unprotectedWrite(TransactionStatus status) { orders.release(); }
                }
                """;
        assertThat(RuleTests.lines(new ModifyingWithoutTransactionalRule(), body)).containsExactly(3);
    }

    @Test
    public void methodReferenceInTransactionTemplateStillExecutesOneQueryPerId() {
        String body = """
                class Updates {
                    TransactionTemplate tx;
                    JdbcTemplate jdbc;
                    public void run(List<Long> ids) {
                        for (Long id : ids) {
                            tx.execute(this::fetch);
                        }
                    }
                    private int fetch(TransactionStatus status) {
                        return jdbc.queryForObject("select count(*) from orders", Integer.class);
                    }
                }
                """;
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), body)).containsExactly(6);
    }

    @Test
    public void asynchronousOrMockedTargetDoesNotInheritTheTemplateTransaction() {
        Map<String, String> sources = Map.of(
                "src/main/java/app/Worker.java", """
                        class Worker {
                            RestTemplate http;
                            @Async public void later(TransactionStatus status) { http.getForObject("later", String.class); }
                            public void now(TransactionStatus status) { http.getForObject("now", String.class); }
                        }
                        """,
                "src/test/java/app/WorkerTest.java", """
                        @SpringBootTest class WorkerTest {
                            TransactionTemplate tx;
                            @MockBean Worker stub;
                            Worker live;
                            @Test public void run() {
                                tx.executeWithoutResult(stub::now);
                                tx.executeWithoutResult(live::later);
                                tx.executeWithoutResult(live::now);
                            }
                        }
                        """);
        assertThat(RuleTests.checkProject(new TransactionalHttpCallRule(), sources))
                .extracting(Violation::line).containsExactly(8);
    }
}
