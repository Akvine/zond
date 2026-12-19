package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.logical.EarlyMessageAcknowledgementRule;
import ru.akvine.zond.rules.logical.CircularDependencyRule;
import ru.akvine.zond.rules.logical.ProfileSpecificBeanMissingRule;
import ru.akvine.zond.rules.support.BeanScopes;
import ru.akvine.zond.rules.logical.IndependentTransactionCommitRule;
import ru.akvine.zond.rules.logical.RedeliveryAfterWriteRule;
import ru.akvine.zond.rules.logical.RetryAdviceInsideTransactionRule;
import ru.akvine.zond.rules.logical.WrongTransactionManagerRule;
import ru.akvine.zond.rules.support.SpringConditions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;
import static ru.akvine.zond.rules.EnterpriseSamples.verify;

public class SpringRuntimePrecisionTest {
    private static final String RETRY = """
            @Configuration @EnableRetry(order=Ordered.LOWEST_PRECEDENCE - 1)
            @EnableTransactionManagement(order=Ordered.HIGHEST_PRECEDENCE + 1) class Config {}
            @Service @Retryable @Transactional class Writer {
                EntityManager em;
                public void write() { em.persist(new Order()); }
            }
            """;
    private static final String ISOLATED = """
            class Audit {
                EntityManager em;
                @Transactional(propagation=Propagation.REQUIRES_NEW)
                public void record() { em.persist(new Log()); }
            }
            class Orders {
                Audit audit;
                private void helper() { audit.record(); }
                @Transactional public void cancel() {
                    helper();
                    throw new IllegalStateException();
                }
            }
            """;
    private static final String MANAGERS = """
            package orders;
            @Configuration @EnableJpaRepositories(basePackages="orders", transactionManagerRef="ordersTx")
            class Config {
                @Bean(name={"ordersTx","primaryTx"}) PlatformTransactionManager tx() { return null; }
            }
            interface OrderRepository extends JpaRepository<Order, Long> {}
            class Service {
                OrderRepository repo;
                @Transactional("archiveTx") public void save(Order order) { persist(order); }
                private void persist(Order order) { repo.save(order); }
            }
            """;

    public SpringConditions read(Path root, String file, String source) throws IOException {
        ConfigFile config = new FileSystemConfigLoader().read(Files.writeString(root.resolve(file), source));
        return SpringConditions.of(new ScanContext(root, List.of(), List.of(config), List.of()));
    }

    @Test
    public void selectsActiveYamlDocumentsAndFollowsReferences(@TempDir Path root) throws IOException {
        SpringConditions active = read(root, "application.yml", """
                spring.profiles.active: payments
                spring.profiles.group.payments: prod,db
                pool.max-size: 4
                limit: ${pool.max-size}
                ---
                spring.config.activate.on-profile: 'prod & db'
                pool.maxSize: 16
                ---
                spring.config.activate.on-profile: test
                pool.max-size: 2
                """);
        assertThat(active.setting("pool.max_size")).contains("16");
        assertThat(active.setting("limit")).contains("16");
    }

    @Test
    public void laterMatchingDocumentWins(@TempDir Path root) throws IOException {
        SpringConditions settings = read(root, "application.properties", """
                spring.profiles.active=prod
                flag=true
                #---
                spring.config.activate.on-profile=!prod
                flag=true
                !---
                spring.config.activate.on-profile=prod
                flag=false
                """);
        assertThat(settings.setting("flag")).contains("false");
    }

    @Test
    public void unknownProfileDoesNotInventValues(@TempDir Path root) throws IOException {
        SpringConditions settings = read(root, "application.yml", """
                always: value
                flag: true
                ---
                spring.config.activate.on-profile: prod
                flag: false
                only: prod
                """);
        assertThat(settings.setting("always")).contains("value");
        assertThat(settings.setting("flag")).isEmpty();
        assertThat(settings.setting("only")).isEmpty();
    }

    @Test
    public void unresolvedAndCyclicPropertiesAreUnknown() {
        SpringConditions settings = SpringConditions.of(sample("""
                @@application.properties
                first=${second}
                second=${first}
                third=${ENV}
                """));
        assertThat(settings.setting("first")).isEmpty();
        assertThat(settings.setting("third")).isEmpty();
    }

    @Test
    public void detectsOrderConstantsAndClassAdvice() {
        verify(new RetryAdviceInsideTransactionRule(), RETRY, RETRY.replace("HIGHEST_PRECEDENCE + 1", "LOWEST_PRECEDENCE"));
    }

    @Test
    public void noRetryForSingleAttemptOrDisabledBean() {
        RetryAdviceInsideTransactionRule rule = new RetryAdviceInsideTransactionRule();
        assertThat(rule.checkContext(sample(RETRY.replace("@Retryable", "@Retryable(maxAttempts=1)")))).isEmpty();
        assertThat(rule.checkContext(sample(RETRY.replace("@Service", "@Service @Profile(\"local\")")
                + "@@application.properties\nspring.profiles.active=prod\n"))).isEmpty();
    }

    @Test
    public void distinguishesProxiedRequiresNewFromNestedSavepoint() {
        verify(new IndependentTransactionCommitRule(), ISOLATED, ISOLATED.replace("REQUIRES_NEW", "NESTED"));
    }

    @Test
    public void ignoresUnrelatedRollbackExclusion() {
        String code = ISOLATED.replace("@Transactional public", "@Transactional(noRollbackFor=ArithmeticException.class) public");
        verify(new IndependentTransactionCommitRule(), code, code.replace("ArithmeticException", "RuntimeException"));
    }

    @Test
    public void checkedExceptionRequiresMatchingRule() {
        String code = ISOLATED.replace("IllegalStateException", "IOException")
                .replace("@Transactional public", "@Transactional(rollbackFor=IOException.class) public");
        verify(new IndependentTransactionCommitRule(), code, code.replace("rollbackFor=IOException", "rollbackFor=SQLException"));
    }

    @Test
    public void selfInvocationDoesNotCreateSecondCommit() {
        String code = """
                class Service {
                    EntityManager em;
                    @Transactional(propagation=Propagation.REQUIRES_NEW)
                    public void persist() { em.persist(new Log()); }
                    @Transactional public void cancel() { this.persist(); throw new IllegalStateException(); }
                }
                """;
        assertThat(new IndependentTransactionCommitRule().checkContext(sample(code))).isEmpty();
    }

    @Test
    public void comparesManagerAliasesAcrossPrivateHelper() {
        verify(new WrongTransactionManagerRule(), MANAGERS, MANAGERS.replace("archiveTx", "primaryTx"));
    }

    @Test
    public void disabledRepositoryConfigurationIsNotUsed() {
        String config = MANAGERS.replace("@Configuration", "@Configuration @Profile(\"dev\")")
                + "@@application.properties\nspring.profiles.active=prod";
        assertThat(new WrongTransactionManagerRule().checkContext(sample(config))).isEmpty();
    }

    @Test
    public void followsForwardedAcknowledgementAndBusinessMethod() {
        String code = """
                class Events {
                    Billing billing;
                    @KafkaListener public void receive(Acknowledgment ack) { confirm(ack); process(); }
                    private void confirm(Acknowledgment token) { token.acknowledge(); }
                    private void process() { billing.charge(); }
                }
                """;
        verify(new EarlyMessageAcknowledgementRule(), code, code.replace("confirm(ack); process();", "process(); confirm(ack);"));
    }

    @Test
    public void rabbitClassListenerWithRequeue() {
        String code = """
                @RabbitListener class Events {
                    Billing billing;
                    @RabbitHandler public void receive(Channel channel) { billing.debit(); reject(channel); }
                    private void reject(Channel token) { token.basicReject(1L, true); }
                }
                """;
        verify(new RedeliveryAfterWriteRule(), code, code.replace("1L, true", "1L, false"));
    }

    @Test
    public void ignoresUnrelatedExistenceCheckAfterWrite() {
        String code = """
                class Events {
                    Billing billing;
                    @KafkaListener public void receive(Acknowledgment ack) {
                        billing.charge();
                        billing.existsById(1L);
                        ack.nack(delay);
                    }
                }
                """;
        verify(new RedeliveryAfterWriteRule(), code, code.replace("billing.charge();",
                "if (billing.existsById(1L)) { return; } billing.charge();"));
    }

    @Test
    public void skipsMutuallyExclusiveHandlersAndAsyncCallbacks() {
        String code = """
                class Events {
                    Billing billing;
                    @KafkaListener public void receive(Acknowledgment ack, boolean empty) {
                        if (empty) { ack.acknowledge(); return; }
                        billing.charge();
                    }
                }
                """;
        verify(new EarlyMessageAcknowledgementRule(), code.replace(" return;", ""), code);
        assertThat(new EarlyMessageAcknowledgementRule().checkContext(sample(code.replace(" return;", "")
                .replace("billing.charge();", "executor.submit(() -> billing.charge());")))).isEmpty();
    }

    @Test
    public void internalTransactionAlsoRollsBackOnUnconditionalFailure() {
        String failing = ISOLATED.replace("em.persist(new Log());", "em.persist(new Log()); throw new IllegalStateException();");
        verify(new IndependentTransactionCommitRule(), ISOLATED, failing);
    }

    @Test
    public void noSynchronousEffectForAsyncProxy() {
        String code = """
                @Service class Sender { public void send() {} }
                @Service class Events {
                    Sender sender;
                    @KafkaListener public void receive(Acknowledgment ack) { ack.acknowledge(); sender.send(); }
                }
                """;
        verify(new EarlyMessageAcknowledgementRule(), code, code.replace("public void send", "@Async public void send"));
    }

    @Test
    public void earlyReturnForAlreadyConfirmedMessage() {
        String source = """
                class Events {
                    Billing billing;
                    @KafkaListener public void receive(Acknowledgment ack, boolean empty) {
                        if (skip(ack, empty)) { return; }
                        billing.charge();
                    }
                    private boolean skip(Acknowledgment a, boolean empty) {
                        if (empty) { a.acknowledge(); return true; }
                        return false;
                    }
                }
                """;
        verify(new EarlyMessageAcknowledgementRule(), source.replace("return true;", "return false;"), source);
    }

    @Test
    public void activeAlternativeFromFactoryPreventsMissingBeanReport() {
        String code = """
                interface Mail {}
                @Service @Profile("dev") class LocalMail implements Mail {}
                class RemoteMail implements Mail {}
                @Configuration class Config {
                    @Bean @Profile("test") RemoteMail client() { return new RemoteMail(); }
                }
                @Service class Consumer { @Autowired Mail mail; }
                @@application.properties
                spring.profiles.active=prod
                """;
        verify(new ProfileSpecificBeanMissingRule(), code, code.replace("@Profile(\"test\")", "@Profile(\"prod\")"));
    }

    @Test
    public void inactiveBeanDoesNotCreateACycleOrSharedState() {
        String code = """
                @Service @Profile("dev") class Local { @Autowired Client client; }
                @Service class Client { @Autowired Local local; }
                @@application.properties
                spring.profiles.active=prod
                """;
        ScanContext context = sample(code);
        SpringConditions.install(List.of(context));
        assertThat(BeanScopes.isSingletonBean(context.sources().getFirst().unit().getClassByName("Local").orElseThrow()))
                .isFalse();
        CircularDependencyRule rule = new CircularDependencyRule();
        assertThat(rule.checkContext(context)).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("active=prod", "active=dev")))).isNotEmpty();
    }

    @Test
    public void ambiguousPersistenceUnitsAndMultiplePackages() {
        String code = MANAGERS.replace("basePackages=\"orders\"", "basePackages={\"billing\",\"orders\"}");
        verify(new WrongTransactionManagerRule(), code, code + """
                @Configuration @EnableJpaRepositories(value="orders", transactionManagerRef="archiveTx")
                class AnotherUnit {}
                """);
    }

    @Test
    public void inactiveListenerDoesNotProcessMessages() {
        String source = """
                @Component @Profile("prod") class Events {
                    Billing billing;
                    @KafkaListener public void receive(Acknowledgment ack) { ack.acknowledge(); billing.charge(); }
                }
                @@application.properties
                spring.profiles.active=prod
                """;
        verify(new EarlyMessageAcknowledgementRule(), source, source.replace("active=prod", "active=test"));
    }
}
