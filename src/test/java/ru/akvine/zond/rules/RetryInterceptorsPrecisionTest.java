package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.AlwaysRetryOperationsRule;
import ru.akvine.zond.rules.logical.ImmediateRabbitRequeueRule;
import ru.akvine.zond.rules.logical.IncompatibleRabbitRetryBuilderRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class RetryInterceptorsPrecisionTest {
    private static final String CODE = """
            import org.springframework.amqp.ImmediateRequeueAmqpException;
            import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
            import org.springframework.amqp.rabbit.retry.RejectAndDontRequeueRecoverer;
            import org.springframework.retry.*;
            import org.springframework.retry.policy.*;
            import org.springframework.retry.support.*;
            import org.springframework.retry.backoff.NoBackOffPolicy;
            class Listeners {
                %s
            }
            """;
    private final Rule unbounded = new AlwaysRetryOperationsRule();
    private final Rule conflict = new IncompatibleRabbitRetryBuilderRule();

    private void check(Rule rule, String member, boolean expected) {
        assertThat(RuleTests.lines(rule, CODE.formatted(member))).as("%s in %s", rule.code(), member)
                .hasSize(expected ? 1 : 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"stateless", "stateful"})
    public void checksSetterOrderAndInstanceIdentity(String kind) {
        String builder = "RetryInterceptorBuilder." + kind + "()";
        String create = "public Object advise() { return " + builder + ".%s.build(); }";
        String policy = "retryPolicy(new SimpleRetryPolicy(3))";
        String delay = "backOffPolicy(new NoBackOffPolicy())";
        String operations = "retryOperations(new RetryTemplate())";
        String options = "backOffOptions(10, 2.0, 100)";
        String max = "maxAttempts(2)";
        check(conflict, create.formatted(policy + "." + delay), false);
        check(conflict, create.formatted(delay + "." + policy), true);
        check(conflict, create.formatted(policy + "." + options), false);
        check(conflict, create.formatted(options + "." + policy), true);
        check(conflict, create.formatted(delay + "." + options), true);
        check(conflict, create.formatted(options + "." + delay), true);
        check(conflict, create.formatted(policy + "." + max), true);
        check(conflict, create.formatted(max + "." + policy), true);
        check(conflict, create.formatted(operations + "." + max), true);
        check(conflict, create.formatted(max + "." + operations), true);
        check(conflict, create.formatted(max + "." + options), false);
        check(conflict, create.formatted(operations + "." + operations), false);
        String split = """
                public Object advise(boolean fallback) {
                    RetryInterceptorBuilder first = %s;
                    RetryInterceptorBuilder second = first;
                    first.maxAttempts(2);
                    return second.retryPolicy(new SimpleRetryPolicy(1));
                }
                """.formatted(builder);
        check(conflict, split, true);
        check(conflict, split.replace("second = first", "second = " + builder), false);
        check(conflict, split.replace("first.maxAttempts(2);",
                "if (fallback) { return first.maxAttempts(2); }"), false);
        check(conflict, split.replace("first.maxAttempts(2);",
                "if (false) { first.maxAttempts(2); }"), false);
    }

    @Test
    public void tracksLastAssignmentBeforeUseOfTemplate() {
        String config = """
                public RetryTemplate template() {
                    RetryTemplate retry = new RetryTemplate();
                    RetryPolicy policy = new AlwaysRetryPolicy();
                    RetryTemplate selected = retry;
                    selected.setRetryPolicy(policy);
                    return retry;
                }
                """;
        check(unbounded, config, true);
        check(unbounded, config.replace("new AlwaysRetryPolicy()", "new SimpleRetryPolicy(3)"), false);
        check(unbounded, config.replace("return retry;", "retry.setRetryPolicy(new NeverRetryPolicy()); return retry;"), false);
        check(unbounded, config.replace("return retry;", "retry.execute(work); retry.setRetryPolicy(new NeverRetryPolicy()); return retry;"), true);
        check(unbounded, config.replace("new AlwaysRetryPolicy()", "new example.AlwaysRetryPolicy()"), false);
        check(unbounded, config.replace("new RetryTemplate()", "new example.RetryTemplate()"), false);
        check(unbounded, "public RetryTemplate create() { return RetryTemplate.builder().infiniteRetry().build(); }", true);
        check(unbounded, "public Object create() { return example.RetryTemplate.builder().infiniteRetry().build(); }", false);
        check(unbounded, "public Object create() { return Generic.builder().infiniteRetry().build(); }", false);
    }

    @Test
    public void attributesTheRetryToTheInterceptorAttachedToTheSelectedFactory() {
        String config = CODE.formatted("""
                @Bean(name="jobs")
                public DirectRabbitListenerContainerFactory create() {
                    DirectRabbitListenerContainerFactory result = new DirectRabbitListenerContainerFactory();
                    result.setAdviceChain(RetryInterceptorBuilder.stateless()
                            .retryPolicy(new AlwaysRetryPolicy())
                            .backOffOptions(100L, 2.0, 1000L)
                            .recoverer(new RejectAndDontRequeueRecoverer())
                            .build());
                    return result;
                }
                @RabbitListener(queues="tasks", containerFactory="jobs")
                public void on(String value) {
                    if (busy(value)) {
                        throw new ImmediateRequeueAmqpException("busy");
                    }
                    store(value);
                }
                """);
        ImmediateRabbitRequeueRule requeue = new ImmediateRabbitRequeueRule();
        assertThat(requeue.checkContext(sample(config))).isEmpty();
        assertThat(RuleTests.lines(unbounded, config)).hasSize(1);
        assertThat(RuleTests.lines(conflict, config)).isEmpty();
        assertThat(requeue.checkContext(sample(config.replace("containerFactory=\"jobs\"", "containerFactory=\"audit\"")))).hasSize(1);
        String limited = config.replace("new AlwaysRetryPolicy()", "new SimpleRetryPolicy(3)");
        assertThat(RuleTests.lines(unbounded, limited)).isEmpty();
        assertThat(requeue.checkContext(sample(limited))).isEmpty();
        assertThat(requeue.checkContext(sample(limited.replace("new RejectAndDontRequeueRecoverer()", "customRecoverer")))).hasSize(1);
    }
}
