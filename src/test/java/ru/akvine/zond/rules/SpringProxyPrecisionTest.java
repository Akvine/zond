package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.AsyncSelfInvocationRule;
import ru.akvine.zond.rules.logical.CacheableSelfInvocationRule;
import ru.akvine.zond.rules.logical.TransactionalSelfInvocationRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class SpringProxyPrecisionTest {
    @Test
    public void recognizesAdviceOnTheOverriddenSignatureAndDistinguishesInjectedProxy() {
        String code = """
                interface Tasks {
                    @Async void send(String id);
                    @Cacheable("entries") String read(String id);
                    @Transactional void save();
                }
                @Service class Jobs implements Tasks {
                    @Autowired Tasks self;
                    public void send(String id) {}
                    public void send(int n) {}
                    public String read(String id) { return id; }
                    public void save() {}
                    public void run() {
                        this.send("x");
                        send(1);
                        read("x");
                        save();
                        self.send("x");
                        self.read("x");
                        self.save();
                    }
                }
                """;
        assertThat(RuleTests.lines(new AsyncSelfInvocationRule(), code)).containsExactly(13);
        assertThat(RuleTests.lines(new CacheableSelfInvocationRule(), code)).containsExactly(15);
        assertThat(RuleTests.lines(new TransactionalSelfInvocationRule(), code)).containsExactly(16);
    }

    @Test
    public void respectsClassLevelAdviceAndRejectsAnUnrelatedAnnotation() {
        String code = """
                @Async class Jobs {
                    public void send() {}
                    public void run() { send(); }
                }
                @jakarta.persistence.Cacheable class Entity {
                    public String name() { return ""; }
                    public String read() { return name(); }
                }
                @org.springframework.cache.annotation.Cacheable("products") class Products {
                    public String name() { return ""; }
                    public String read() { return name(); }
                }
                """;
        assertThat(RuleTests.lines(new AsyncSelfInvocationRule(), code)).containsExactly(3);
        assertThat(RuleTests.lines(new CacheableSelfInvocationRule(), code)).containsExactly(11);
    }

    @Test
    public void evaluatedPropagationDependsOnTheActualCallingContext() {
        List<Violation> issues = RuleTests.check(new TransactionalSelfInvocationRule(), """
                class Service {
                    @Transactional(propagation = Propagation.NOT_SUPPORTED)
                    public void run() {
                        save();
                        optional();
                        required();
                        txTemplate.execute(status -> { save(); return null; });
                    }
                    TransactionTemplate txTemplate;
                    @Transactional public void save() {}
                    @Transactional(propagation = Propagation.SUPPORTS) public void optional() {}
                    @Transactional(propagation = Propagation.MANDATORY) public void required() {}
                    @Transactional public void active() { run(); }
                }
                """);
        assertThat(issues).extracting(Violation::line).containsExactly(4, 6, 13);
        assertThat(issues.get(1).message()).contains("MANDATORY");
        assertThat(issues.get(2).message()).contains("NOT_SUPPORTED");
    }
}
