package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import static ru.akvine.zond.rules.EnterpriseSamples.sample;
import static ru.akvine.zond.rules.EnterpriseSamples.verify;

import org.junit.jupiter.api.Test;

import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.AckBeforeAsyncCompletionRule;
import ru.akvine.zond.rules.concurrency.AsyncMutableArgumentRule;
import ru.akvine.zond.rules.logical.CacheKeyMissingParameterRule;
import ru.akvine.zond.rules.logical.ConditionalUpdateResultIgnoredRule;
import ru.akvine.zond.rules.logical.PaginationOverChangingDatasetRule;
import ru.akvine.zond.rules.logical.TransactionTimeoutExceededRule;
import ru.akvine.zond.rules.logical.WriteAfterTransactionCommitRule;
import ru.akvine.zond.rules.resources.DatabaseConnectionBudgetExceededRule;
import ru.akvine.zond.rules.resources.JvmHeapExceedsContainerMemoryRule;
import ru.akvine.zond.rules.streams.IgnoredReactivePublisherRule;
import ru.akvine.zond.rules.streams.ReactiveMapInsteadOfFlatMapRule;

import java.util.Map;

class EnterpriseBoundariesTest {
    @Test
    public void proxyAndConfiguredDepthAcrossFiles() {
        WriteAfterTransactionCommitRule rule = new WriteAfterTransactionCommitRule();
        String code = """
                class Listener {
                    Worker worker;
                    @TransactionalEventListener public void paid(Payment e) { worker.record(e); }
                }
                @@Worker.java
                class Worker {
                    AuditRepository audits;
                    public void record(Payment e) { audits.save(e); }
                }
                """;
        verify(rule, code, code.replace("public void record", "@Transactional(propagation=Propagation.REQUIRES_NEW) public void record"));
        Violation result = rule.checkContext(sample(code)).getFirst();
        assertThat(result.line()).isEqualTo(3);
        assertThat(result.message()).contains("paid → record → save");
        rule.setSettings(RuleSettings.of(Map.of("jr-566.max-call-depth", "0")));
        assertThat(rule.checkContext(sample(code))).isEmpty();
    }

    @Test
    public void onlyWaitsInSamePathCount() {
        TransactionTimeoutExceededRule rule = new TransactionTimeoutExceededRule();
        String code = """
                class Job {
                    Client client;
                    @Transactional(timeout=5) public void run(){ TimeUnit.SECONDS.sleep(2); client.fetch(); }
                }
                class Client {
                    @Retryable(maxAttempts=3, backoff=@Backoff(delay=2000))
                    public void fetch(){}
                }
                """;
        verify(rule, code, code.replace("maxAttempts=3", "maxAttempts=2"));
        assertThat(rule.checkContext(sample("""
                class Job {
                    @Transactional(timeout=5) public void run(){
                        if (flag) Thread.sleep(4000); else Thread.sleep(4000);
                    }
                }
                """))).isEmpty();
    }

    @Test
    public void checkConditionalUpdateThroughRepository() {
        String code = """
                interface Orders extends JpaRepository<Order, Long> {
                    @Modifying @Query("update Order o set o.state=:next where o.id=:id and o.state=:prev")
                    int claim(long id, int prev, int next);
                }
                class S { Orders orders; void run(){ orders.claim(1,2,3); } }
                """;
        verify(new ConditionalUpdateResultIgnoredRule(), code, code.replace("orders.claim(1,2,3);",
                "if (orders.claim(1,2,3) == 0) throw new IllegalStateException();"));
    }

    @Test
    public void pageFilterMustChangeOnTheIteratedRows() {
        String code = """
                class Job { OrderRepository repo;
                    void run() {
                        for(int page=0; page<10; page++) {
                            var orders=repo.findByStatus(NEW, PageRequest.of(page,100));
                            for(Order current: orders) current.setStatus(DONE);
                            repo.saveAll(orders);
                        }
                    }
                }
                """;
        verify(new PaginationOverChangingDatasetRule(), code, code.replace("current.setStatus", "another.setStatus"));
    }

    @Test
    public void asyncProxyVersusSelfInvocation() {
        String code = """
                class Worker {
                    Worker proxy;
                    @Async public void send(Order o){}
                    void run(Order order){ proxy.send(order); order.setStatus(DONE); }
                }
                """;
        verify(new AsyncMutableArgumentRule(), code, code.replace("proxy.send", "this.send"));
    }

    @Test
    public void waitForAnotherFutureDoesNotProtectAck() {
        String code = """
                class S {
                    ExecutorService pool;
                    @KafkaListener(topics="in") public void on(Payment p, Acknowledgment ack) {
                        var f=pool.submit(() -> pay(p));
                        other.get();
                        ack.acknowledge();
                    }
                }
                """;
        verify(new AckBeforeAsyncCompletionRule(), code, code.replace("other.get()", "f.get()"));
    }

    @Test
    public void jdbcConditionalAndUnconditional() {
        String code = """
                class Job {
                    void run(Connection db){
                        var statement=db.prepareStatement("update jobs set status=? where id=? and status=?");
                        statement.executeUpdate();
                    }
                }
                """;
        verify(new ConditionalUpdateResultIgnoredRule(), code, code.replace(" and status=?", ""));
    }

    @Test
    public void generatorAndExplicitKeyAreDifferentContracts() {
        String code = """
                class S {
                    @Cacheable(value="prices", key="#id")
                    public Price find(int id, Currency currency) { return repo.find(id, currency); }
                }
                """;
        verify(new CacheKeyMissingParameterRule(), code, code.replace("key=\"#id\"", "keyGenerator=\"keys\""));
    }

    @Test
    public void synchronousCrudAndJavaStreamsAreNotReactive() {
        String code = """
                class S {
                    CrudRepository repo;
                    void run(List<Order> orders){ orders.stream().map(o -> repo.save(o)).toList(); repo.save(order); }
                }
                """;
        assertThat(new IgnoredReactivePublisherRule().checkContext(sample(code))).isEmpty();
        assertThat(new ReactiveMapInsteadOfFlatMapRule().checkContext(sample(code))).isEmpty();
    }

    @Test
    public void connectionBudgetCanBeConfiguredWithoutChangingTheApplication() {
        DatabaseConnectionBudgetExceededRule rule = new DatabaseConnectionBudgetExceededRule();
        ScanContext context = sample("""
                @@application.properties
                spring.datasource.hikari.maximum-pool-size=20
                """);
        assertThat(rule.checkContext(context)).isEmpty();
        rule.setSettings(RuleSettings.of(Map.of("jr-622.connection-budget", "10")));
        assertThat(rule.checkContext(context)).hasSize(1);
    }

    @Test
    public void containerLimitsDoNotLeakAcrossSidecars() {
        String manifest = """
                @@deployment.yml
                apiVersion: v1
                kind: Pod
                spec:
                  containers:
                    - name: service
                      args: ["-Xmx1g"]
                      resources: {limits: {memory: 2Gi}}
                    - name: sidecar
                      resources: {limits: {memory: 256Mi}}
                """;
        verify(new JvmHeapExceedsContainerMemoryRule(), manifest.replace("2Gi", "768Mi"), manifest);
    }
}
