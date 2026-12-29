package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.akvine.zond.rules.logical.TransactionalSelfInvocationRule;

import static org.assertj.core.api.Assertions.assertThat;

public class TransactionProxyPrecisionTest {
    private static final TransactionalSelfInvocationRule RULE = new TransactionalSelfInvocationRule();

    public static class Entry {
        @Transactional
        public boolean active() {
            return TransactionSynchronizationManager.isActualTransactionActive();
        }

        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        public boolean suspended() {
            return TransactionSynchronizationManager.isActualTransactionActive();
        }
    }

    @ParameterizedTest
    @EnumSource(value = Propagation.class, names = {"REQUIRED", "REQUIRES_NEW", "SUPPORTS", "NOT_SUPPORTED", "NEVER", "NESTED"})
    public void comparesARealSpringProxyWithDirectInvocation(Propagation propagation) {
        DataSourceTransactionManager manager = new DataSourceTransactionManager(new DriverManagerDataSource("jdbc:h2:mem:"));
        Entry target = new Entry();
        TransactionInterceptor advice = new TransactionInterceptor();
        advice.setTransactionManager(manager);
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        advice.afterPropertiesSet();
        ProxyFactory factory = new ProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAdvice(advice);
        Entry proxy = (Entry) factory.getProxy();
        TransactionTemplate template = new TransactionTemplate(manager);
        template.setPropagationBehavior(propagation.value());
        boolean direct = Boolean.TRUE.equals(template.execute(status -> {
            assertThat(proxy.active()).isTrue();
            assertThat(proxy.suspended()).isFalse();
            assertThat(target.suspended()).isEqualTo(target.active());
            return target.active();
        }));

        String body = """
                class Entry {
                    @Transactional public void active() {}
                    @Transactional(propagation=Propagation.NOT_SUPPORTED) public void suspended() {}
                    public void run() {
                        TransactionTemplate tx = new TransactionTemplate(manager);
                        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_MODE);
                        tx.executeWithoutResult(status -> {
                            active();
                            suspended();
                        });
                    }
                }
                """.replace("MODE", propagation.name());
        assertThat(RuleTests.lines(RULE, body)).containsExactly(direct ? 9 : 8);
    }

    @Test
    public void tracesNestedTemplatesThroughPrivateMethods() {
        String body = """
                class Entries {
                    @Transactional public void run(TransactionTemplate outer, TransactionTemplate inner) {
                        outer.setPropagationBehaviorName("PROPAGATION_NOT_SUPPORTED");
                        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);
                        outer.executeWithoutResult(one -> inner.executeWithoutResult(two -> bridge()));
                    }
                    private void bridge() { nested(); }
                    private void nested() {
                        save();
                        skip();
                    }
                    @Transactional public void save() {}
                    @Transactional(propagation=Propagation.NOT_SUPPORTED) public void skip() {}
                }
                """;
        assertThat(RuleTests.lines(RULE, body)).containsExactly(9);
        assertThat(RuleTests.lines(RULE, body.replace("PROPAGATION_SUPPORTS", "PROPAGATION_REQUIRED")))
                .containsExactly(10);
    }

    @Test
    public void mergesAllReachableInvocationsInARecursiveHelper() {
        String body = """
                class Entry {
                    @Transactional public void active() { first(true); }
                    public void outside() { first(false); }
                    private void first(boolean more) {
                        if (more) { first(false); }
                        save();
                        skip();
                    }
                    @Transactional public void save() {}
                    @Transactional(propagation=Propagation.NEVER) public void skip() {}
                }
                """;
        assertThat(RuleTests.lines(RULE, body)).containsExactly(6, 7);
        assertThat(RuleTests.lines(RULE, body.replace("public void outside()", "@Transactional public void outside()")))
                .containsExactly(7);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "TransactionTemplate t = new TransactionTemplate(manager, new DefaultTransactionDefinition(4));",
            "DefaultTransactionDefinition d = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NOT_SUPPORTED); TransactionTemplate t = new TransactionTemplate(manager, d);",
            "DefaultTransactionDefinition d = new DefaultTransactionDefinition(); d.setPropagationBehavior(4); TransactionTemplate t = new TransactionTemplate(manager, d); d.setPropagationBehavior(0);",
            "TransactionTemplate t = new TransactionTemplate(manager); TransactionTemplate copy = t; copy.setPropagationBehavior(4);",
            "TransactionTemplate copy = new TransactionTemplate(manager); copy.setPropagationBehavior(4); TransactionTemplate t = copy;",
            "TransactionTemplate first = new TransactionTemplate(manager); first.setPropagationBehavior(4); TransactionTemplate t = new TransactionTemplate(manager, first); first.setPropagationBehavior(0);",
            "TransactionTemplate t = new TransactionTemplate(manager); t.setPropagationBehavior(0); t = new TransactionTemplate(manager, new DefaultTransactionDefinition(4));",
            "TransactionTemplate t = new TransactionTemplate(manager); t.setPropagationBehavior(Propagation.NOT_SUPPORTED.value());",
            "TransactionTemplate t = new TransactionTemplate(manager); final String name = \"PROPAGATION_NOT_SUPPORTED\"; t.setPropagationBehaviorName(name);",
            "TransactionTemplate t = new TransactionTemplate(manager); final int mode = TransactionDefinition.PROPAGATION_NOT_SUPPORTED; t.setPropagationBehavior(mode);"
    })
    public void associatesSettingsWithTheInstanceAndCopyTime(String setup) {
        String body = """
                class Entry {
                    @Transactional public void run() {
                        SETUP
                        t.executeWithoutResult(status -> {
                            save();
                            skip();
                        });
                    }
                    @Transactional public void save() {}
                    @Transactional(propagation=Propagation.NOT_SUPPORTED) public void skip() {}
                }
                """.replace("SETUP", setup);
        assertThat(RuleTests.lines(RULE, body)).containsExactly(5);
        assertThat(RuleTests.lines(RULE, body.replace("4", "0")
                .replace("PROPAGATION_NOT_SUPPORTED", "PROPAGATION_REQUIRED")
                .replace("NOT_SUPPORTED.value()", "REQUIRED.value()"))).containsExactly(6);
    }
}
