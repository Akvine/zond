package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DuplicateRabbitAcknowledgementRule;
import ru.akvine.zond.rules.logical.ImmediateRabbitRequeueRule;
import ru.akvine.zond.rules.logical.ListenerWithoutDeadLetterRule;
import ru.akvine.zond.rules.logical.ManualAckMisuseRule;
import ru.akvine.zond.rules.logical.RabbitAcknowledgementChannelRule;
import ru.akvine.zond.rules.logical.RabbitAcknowledgementConflictRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class DeliverySettlementPrecisionTest {
    private static final String HANDLER = """
            import org.springframework.amqp.rabbit.annotation.RabbitListener;
            import com.rabbitmq.client.Channel;
            class Jobs {
                private static final boolean AGAIN = true;
                @RabbitListener(queues = "jobs", ackMode = "MANUAL")
                public void receive(Channel original, long tag, boolean redelivered, int attempt) throws Exception {
                    Channel ch = original;
                    long id = tag;
                    %s
                }
            }
            """;
    private final Rule requeue = new ImmediateRabbitRequeueRule();
    private final Rule repeated = new DuplicateRabbitAcknowledgementRule();
    private final Rule channel = new RabbitAcknowledgementChannelRule();
    private final Rule conflict = new RabbitAcknowledgementConflictRule();
    private final Rule manual = new ManualAckMisuseRule();

    private void check(Rule rule, String action, boolean expected) {
        assertThat(RuleTests.lines(rule, HANDLER.formatted(action))).as("%s in %s", rule.code(), action)
                .hasSize(expected ? 1 : 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ch.basicNack(id, false, AGAIN);", "ch.basicReject(id, AGAIN);"})
    public void aBoundedRequeueTerminatesForPoisonMessages(String response) {
        check(requeue, response, true);
        check(requeue, response.replace("AGAIN", "false"), false);
        check(requeue, "if (!redelivered) { " + response + " }", false);
        check(requeue, "if (redelivered) { return; } " + response, false);
        check(requeue, "if (redelivered) { " + response + " }", true);
        check(requeue, "if (attempt < 3) { " + response + " }", false);
        check(requeue, "if (attempt >= 3) { return; } " + response, false);
        check(requeue, "if (attempt > 3) { " + response + " }", true);
        check(requeue, "if (false) { " + response + " }", false);
        check(manual, response, false);
    }

    @Test
    public void checksDeliveryTagIdentityAndControlFlow() {
        check(repeated, "ch.basicAck(id, false); original.basicNack(tag, false, false);", true);
        check(repeated, "ch.basicReject(id, false); original.basicAck(tag, false);", true);
        check(repeated, "if (redelivered) { ch.basicReject(id, false); } original.basicAck(tag, false);", true);
        check(repeated, "if (redelivered) { ch.basicReject(id, false); return; } original.basicAck(tag, false);", false);
        check(repeated, "if (redelivered) { ch.basicReject(id, false); } else { original.basicAck(tag, false); }", false);
        check(repeated, "ch.basicAck(id, false); original.basicAck(tag + 1, false);", false);
        check(manual, "ch.basicAck(id, false); original.basicAck(tag + 1, false);", false);
        check(manual, "if (false) { ch.basicAck(tag, false); }", true);
        check(manual, "try { ch.basicAck(tag, false); } catch (Exception e) { original.basicReject(id, false); }", false);
    }

    @Test
    public void checksModesAliasesAndHelpers() {
        String answer = "Channel response = ch.getConnection().createChannel(); response.basicAck(id, false);";
        check(channel, answer, true);
        check(channel, answer.replace("ch.getConnection().createChannel()", "ch"), false);
        check(channel, answer.replace("response.basicAck", "ch.basicAck"), false);
        String manualAck = HANDLER.formatted("ch.basicAck(id, false);");
        assertThat(RuleTests.lines(conflict, manualAck)).isEmpty();
        assertThat(RuleTests.lines(conflict, manualAck.replace("MANUAL", "AUTO"))).hasSize(1);
        assertThat(RuleTests.lines(conflict, manualAck.replace("MANUAL", "NONE"))).hasSize(1);
        assertThat(RuleTests.lines(conflict, manualAck.replace("MANUAL", "AUTO")
                .replace("com.rabbitmq.client.Channel", "example.Channel"))).isEmpty();
        String helper = HANDLER.formatted("retry(ch, id);").stripTrailing();
        helper = helper.substring(0, helper.length() - 1) + """
                private void retry(Channel source, long id) throws Exception {
                    source.basicReject(id, true);
                }
                }
                """;
        assertThat(RuleTests.lines(requeue, helper)).hasSize(1);
        assertThat(RuleTests.lines(requeue, helper.replace("retry(ch, id);", "if (!redelivered) { retry(ch, id); }"))).isEmpty();
    }

    private List<Violation> policy(String code) {
        return new ListenerWithoutDeadLetterRule().checkContext(sample(code));
    }

    @Test
    public void protectionDoesNotSpreadToUnrelatedKafkaListeners() {
        String service = """
                class Intake {
                    @RetryableTopic(attempts="3") @KafkaListener(topics="stock")
                    public void stock(String payload) { process(payload); }
                    @KafkaListener(topics="invoices")
                    public void invoice(String payload) { process(payload); }
                }
                """;
        assertThat(policy(service)).singleElement().satisfies(issue -> assertThat(issue.message()).contains("invoice"));
        String stream = "\n@@application.properties\nspring.cloud.stream.kafka.bindings.other.consumer.enable-dlq=";
        assertThat(policy(service + stream + "false")).hasSize(1);
        assertThat(policy(service + stream + "true")).hasSize(1);
        assertThat(policy(service.replace("@KafkaListener(topics=\"invoices\")",
                "@KafkaListener(topics=\"invoices\", errorHandler=\"audit\")"))).isEmpty();
        assertThat(policy(service + "class Helper { DefaultErrorHandler unused; }")).hasSize(1);
        assertThat(policy(service + "class Config { @Bean DefaultErrorHandler handler() { return new DefaultErrorHandler(); } }"))
                .isEmpty();
    }

    @Test
    public void onlyTheReturnedFactoryAndMatchingBeanNameCount() {
        String config = """
                class Config {
                    @Bean(name="critical")
                    public ConcurrentKafkaListenerContainerFactory<String,String> listenerFactory() {
                        ConcurrentKafkaListenerContainerFactory<String,String> first = new ConcurrentKafkaListenerContainerFactory<>();
                        ConcurrentKafkaListenerContainerFactory<String,String> second = new ConcurrentKafkaListenerContainerFactory<>();
                        first.setCommonErrorHandler(new DefaultErrorHandler());
                        return first;
                    }
                }
                class Intake {
                    @KafkaListener(topics="invoices", containerFactory="critical")
                    public void invoice(String payload) { process(payload); }
                }
                """;
        assertThat(policy(config)).isEmpty();
        assertThat(policy(config.replace("return first", "return second"))).hasSize(1);
        assertThat(policy(config.replace("containerFactory=\"critical\"", "containerFactory=\"other\""))).hasSize(1);
        assertThat(policy(config.replace("new DefaultErrorHandler()", "null"))).hasSize(1);
    }

    @Test
    public void queuePolicyCoversOnlyTheNamedQueue() {
        String config = """
                class Config {
                    @Bean public Queue jobs() {
                        return QueueBuilder.durable("jobs").withArgument("x-dead-letter-exchange","errors").build();
                    }
                }
                class Intake {
                    @RabbitListener(queues="jobs") public void jobs(String payload) { process(payload); }
                    @RabbitListener(queues="payments") public void pay(String payload) { process(payload); }
                }
                """;
        assertThat(policy(config)).singleElement().satisfies(issue -> assertThat(issue.message()).contains("pay"));
        assertThat(policy(config.replace("queues=\"payments\"", "queues=\"jobs\""))).isEmpty();
        assertThat(policy(config.replace("queues=\"jobs\"", "queues={\"jobs\",\"other\"}"))).hasSize(2);
        assertThat(policy(config.replace("x-dead-letter-exchange", "x-message-ttl"))).hasSize(2);
    }

    @Test
    public void selectsActiveProfileAndContainerKind() {
        String service = """
                class Intake {
                    @RabbitListener(queues="jobs") public void jobs(String payload) { process(payload); }
                }
                @@application.properties
                spring.profiles.active=prod
                spring.rabbitmq.listener.type=direct
                spring.rabbitmq.listener.simple.retry.enabled=true
                @@application-dev.properties
                spring.rabbitmq.listener.direct.default-requeue-rejected=false
                """;
        assertThat(policy(service)).hasSize(1);
        assertThat(policy(service.replace("active=prod", "active=dev"))).isEmpty();
        assertThat(policy(service.replace("type=direct", "type=simple"))).isEmpty();
        assertThat(policy(service.replace("type=direct", "type=simple").replace("enabled=true", "enabled=false"))).hasSize(1);
        assertThat(policy(service.replace("type=direct", "type=simple").replace("queues=", "containerFactory=\"custom\", queues="))).hasSize(1);
    }

    @Test
    public void aManualResponseOrBrokerAutoAckHaveTheirOwnDiagnostics() {
        String ack = HANDLER.formatted("ch.basicAck(id, false);");
        assertThat(policy(ack)).isEmpty();
        assertThat(policy(ack.replace("MANUAL", "AUTO"))).isEmpty();
        String consumer = HANDLER.formatted("process(id);").replace("MANUAL", "AUTO");
        assertThat(policy(consumer.replace("AUTO", "NONE"))).isEmpty();
        assertThat(policy(consumer)).hasSize(1);
        String guarded = consumer.replace("process(id);", "try { process(id); } catch (Exception ignored) { }");
        assertThat(policy(guarded)).isEmpty();
        assertThat(policy(guarded.replace("try {", "record(id); try {"))).hasSize(1);
    }

    @Test
    public void resolvesAckSettingsWithExplicitOverrideAndProfile() {
        String handler = HANDLER.formatted("ch.basicAck(id, false);");
        String property = """
                @@application.properties
                spring.profiles.active=dev
                spring.rabbitmq.listener.type=direct
                spring.rabbitmq.listener.direct.acknowledge-mode=auto
                spring.rabbitmq.listener.simple.acknowledge-mode=manual
                @@application-prod.properties
                spring.rabbitmq.listener.direct.acknowledge-mode=manual
                """;
        String code = handler.replace(", ackMode = \"MANUAL\"", "") + property;
        assertThat(conflicts(code)).hasSize(1);
        assertThat(conflicts(handler + property)).isEmpty();
        assertThat(conflicts(code.replace("active=dev", "active=prod"))).isEmpty();
        assertThat(conflicts(code.replace("type=direct", "type=simple"))).isEmpty();
        assertThat(conflicts(code.replace("queues =", "containerFactory=\"jobs\", queues ="))).isEmpty();
        String explicit = handler.replace("MANUAL", "${jobs.mode}") + property;
        assertThat(conflicts(explicit)).isEmpty();
        assertThat(conflicts(explicit.replace("spring.profiles", "jobs.mode=AUTO\nspring.profiles"))).hasSize(1);
    }

    @Test
    public void followsOnlyAFactoryReturnedByTheSelectedBean() {
        String handler = HANDLER.formatted("ch.basicAck(id, false);")
                .replace("ackMode = \"MANUAL\"", "containerFactory = \"jobs\"");
        String config = """
                class Config {
                    @Bean public SimpleRabbitListenerContainerFactory jobs() {
                        SimpleRabbitListenerContainerFactory a = new SimpleRabbitListenerContainerFactory();
                        SimpleRabbitListenerContainerFactory b = new SimpleRabbitListenerContainerFactory();
                        a.setAcknowledgeMode(AcknowledgeMode.AUTO);
                        b.setAcknowledgeMode(AcknowledgeMode.MANUAL);
                        return a;
                    }
                }
                """;
        assertThat(conflicts(handler + config)).hasSize(1);
        assertThat(conflicts(handler + config.replace("return a", "return b"))).isEmpty();
        assertThat(conflicts(handler + config.replace("jobs()", "batch()"))).isEmpty();
        assertThat(conflicts(handler + config.replace("return a", "a.setAcknowledgeMode(AcknowledgeMode.MANUAL); return a")))
                .isEmpty();
    }

    private List<Violation> conflicts(String files) {
        return new RabbitAcknowledgementConflictRule().checkContext(sample(files));
    }

    @Test
    public void aLoggingPrefixDoesNotTurnCaughtErrorsIntoRequeues() {
        String body = """
                class Results {
                    @RabbitListener(queues="events")
                    public void update(Event message) {
                        log.debug("{}", message.getUser().getName());
                        try {
                            store(message);
                        } catch (Exception failure) {
                            log.error("not saved", failure);
                        }
                    }
                }
                """;
        assertThat(policy(body)).isEmpty();
        assertThat(policy(body.replace("message.getUser().getName()", "saveAndGetId(message)"))).hasSize(1);
        assertThat(policy(body.replace("log.debug", "store(message); log.debug"))).hasSize(1);
        assertThat(policy(body.replace("catch (Exception", "catch (RetryLater retry) { throw retry; } catch (Exception")))
                .hasSize(1);
        assertThat(policy(body
                .replace("log.error(\"not saved\", failure);", "throw failure;"))).hasSize(1);
    }

    @Test
    public void immediateRequeueWithoutChannelCanCrossATypedCatchAndAHelper() {
        String service = """
                import org.springframework.amqp.ImmediateRequeueAmqpException;
                class Jobs {
                    @RabbitListener(queues="jobs")
                    public void consume(String job, int attempt) {
                        retry(job);
                    }
                    private void retry(String value) {
                        try {
                            if (busy(value)) {
                                throw new ImmediateRequeueAmqpException("locked");
                            }
                        } catch (ImmediateRequeueAmqpException retry) {
                            throw retry;
                        } catch (Exception ignored) {
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(requeue, service)).hasSize(1);
        assertThat(policy(service)).isEmpty();
        assertThat(RuleTests.lines(requeue, service.replace("retry(job);", "if (attempt < 4) { retry(job); }"))).isEmpty();
        assertThat(RuleTests.lines(requeue, service.replace("throw retry;", "storeForReview(value);"))).isEmpty();
        assertThat(RuleTests.lines(requeue, service.replace("busy(value)", "false"))).isEmpty();
        assertThat(RuleTests.lines(requeue, service.replace("org.springframework.amqp.", "example."))).isEmpty();
        assertThat(RuleTests.lines(requeue, service.replace("queues=", "ackMode=\"NONE\", queues="))).isEmpty();
        String config = "\n@@application.properties\nspring.rabbitmq.listener.simple.default-requeue-rejected=false\n";
        assertThat(new ImmediateRabbitRequeueRule().checkContext(sample(service + config))).hasSize(1);
    }

    @Test
    public void disabledComponentDoesNotRequireKafkaErrorHandling() {
        String service = """
                @ConditionalOnProperty(name="jobs.active", havingValue="true")
                class Jobs {
                    @KafkaListener(topics="jobs")
                    public void consume(String job) { handle(job); }
                }
                @@application.properties
                jobs.active=false
                """;
        assertThat(policy(service)).isEmpty();
        assertThat(policy(service.replace("active=false", "active=true"))).hasSize(1);
    }

    @Test
    public void attributesADelegatedRequeueToTheCallerWithoutAnInterceptor() {
        String service = """
                import org.springframework.amqp.ImmediateRequeueAmqpException;
                import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
                import org.springframework.retry.policy.AlwaysRetryPolicy;
                class Jobs {
                    @Bean(name="managed")
                    public DirectRabbitListenerContainerFactory managed() {
                        DirectRabbitListenerContainerFactory factory = new DirectRabbitListenerContainerFactory();
                        factory.setAdviceChain(RetryInterceptorBuilder.stateless()
                                .retryPolicy(new AlwaysRetryPolicy()).build());
                        return factory;
                    }
                    @RabbitListener(queues="batch", containerFactory="managed")
                    public void batch(String value) { retry(value); }
                    @RabbitListener(queues="jobs", containerFactory="managed")
                    public void process(String value) { retry(value); }
                    @RabbitListener(queues="waiting", containerFactory="other")
                    public void overdue(String value) { retry(value); }
                    private void retry(String value) {
                        if (busy(value)) {
                            throw new ImmediateRequeueAmqpException("locked");
                        }
                    }
                }
                """;
        ImmediateRabbitRequeueRule rule = new ImmediateRabbitRequeueRule();
        assertThat(rule.checkContext(sample(service))).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("overdue");
            assertThat(issue.steps()).isEmpty();
        });
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(rule.checkContext(sample(service))).singleElement().satisfies(issue -> {
            assertThat(issue.steps()).hasSize(2);
            assertThat(issue.steps().getFirst().action()).contains("overdue");
        });
        assertThat(rule.checkContext(sample(service.replace("containerFactory=\"other\"", "containerFactory=\"managed\"")))).isEmpty();
    }
}
