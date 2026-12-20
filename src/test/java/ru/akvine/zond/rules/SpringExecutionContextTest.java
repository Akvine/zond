package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;
import ru.akvine.zond.rules.logical.TransactionalRollbackForCheckedExceptionRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.resources.TransactionalHttpCallRule;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.MethodEffects;
import ru.akvine.zond.rules.support.TestTransactions;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class SpringExecutionContextTest {
    private static final String PARTNER = """
            class Partner {
                RestTemplate rest;
                public String send() { return rest.getForObject("https://example.invalid", String.class); }
            }
            """;

    @ParameterizedTest
    @ValueSource(ints = {0, 3, 4, 12})
    public void successfulCallsInTestsCannotCancelNullableResponse(int count) {
        List<SourceFile> project = RuleTests.project(Map.of(
                "app/src/main/java/Jobs.java", """
                        class Feed {
                            ResponseEntity<String> response;
                            @Nullable public String payload() { return response.getBody(); }
                        }
                        @Component class Jobs {
                            Feed feed;
                            @Scheduled(fixedDelay = 60000) public boolean sync() {
                                String text = feed.payload();
                                return text.isBlank();
                            }
                        }
                        """,
                "app/src/test/java/FeedTest.java",
                "class FeedTest { Feed feed; @Test public void read() { " + "feed.payload();".repeat(count) + " } }"));
        MethodDeclaration payload = method(project, "payload");
        CallGraph graph = CallGraph.of(project);
        assertThat(graph.callsTo(payload)).hasSize(1);
        assertThat(graph.testCallsTo(payload)).hasSize(count);
        assertThat(new PossibleNullDereferenceRule().checkProject(project))
                .extracting(Violation::line).contains(9);
    }

    @Test
    public void overridesFromTestSourcesDoNotBelongToProductionDispatch() {
        List<SourceFile> project = RuleTests.project(Map.of(
                "src/main/java/Feed.java", "class Feed { public String read() { return null; } }",
                "src/test/java/Stub.java", "class Stub extends Feed { @Override public String read() { return \"ok\"; } }"));
        CallGraph graph = CallGraph.of(project);
        MethodDeclaration original = project.stream().filter(source -> source.path().endsWith("Feed.java"))
                .findFirst().orElseThrow().nodesOf(MethodDeclaration.class).getFirst();
        assertThat(graph.overrides(original)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"@MockBean", "@MockitoBean", "@Mock"})
    public void inheritedSetupDoesNotSendButArgumentsExecute(String annotation) {
        List<Violation> findings = RuleTests.checkProject(new TransactionalHttpCallRule(), Map.of(
                "src/main/java/Partner.java", PARTNER,
                "src/test/java/Base.java", """
                        @SpringBootTest class Base {
                            %s protected Partner partner;
                            protected Partner live;
                            public void arrange() { Mockito.when(partner.send()).thenReturn("OK"); }
                        }
                        """.formatted(annotation),
                "src/test/java/ChildTest.java", """
                        class ChildTest extends Base {
                            @Test @Transactional public void run() {
                                arrange();
                                Mockito.when(partner.send()).thenReturn("OK");
                                Mockito.verify(partner).send();
                                Mockito.doReturn("OK").when(partner).send();
                                Mockito.when(partner.send()).thenReturn(live.send());
                            }
                        }
                        """));
        assertThat(findings).extracting(Violation::line).containsExactly(7);
    }

    @Test
    public void preservesSpyRealMethodAndRealReceiverWithShadowedName() {
        List<Violation> findings = RuleTests.checkProject(new TransactionalHttpCallRule(), Map.of(
                "src/main/java/Partner.java", PARTNER,
                "src/test/java/PartnerTest.java", """
                        @SpringBootTest class PartnerTest {
                            @SpyBean Partner spy;
                            @MockitoBean Partner explicit;
                            @MockBean Partner partner;
                            @Transactional @Test public void sends() {
                                Mockito.when(spy.send()).thenReturn("OK");
                                Mockito.verify(spy).send();
                                Mockito.doReturn("OK").when(spy).send();
                                Mockito.when(explicit.send()).thenCallRealMethod();
                                explicit.send();
                                Partner partner = new Partner();
                                partner.send();
                            }
                        }
                        """));
        assertThat(findings).extracting(Violation::line).contains(6, 10, 12).doesNotContain(7, 8, 9);
    }

    @Test
    public void mockConfigurationRespectsReceiverIdentityTestBoundariesAndOrder() {
        List<Violation> findings = RuleTests.checkProject(new TransactionalHttpCallRule(), Map.of(
                "src/main/java/Partner.java", PARTNER,
                "src/test/java/PartnerTest.java", """
                        @SpringBootTest class PartnerTest {
                            @MockBean Partner partner;
                            @Test @Transactional public void run() {
                                Partner alias = partner;
                                alias.send();
                                Mockito.when(alias.send()).thenReturn("OK");
                                Mockito.when(alias.send()).thenCallRealMethod();
                                partner.send();
                                Mockito.reset(partner);
                                partner.send();
                            }
                            @Test @Transactional public void isolated() {
                                partner.send();
                                Mockito.doCallRealMethod().when(partner).send();
                                this.partner.send();
                            }
                            @Test @Transactional public void sameLocalName() {
                                Partner partner = Mockito.mock(Partner.class);
                                partner.send();
                                partner = new Partner();
                                partner.send();
                                this.partner.send();
                            }
                            @Test @Transactional public void anotherTest() {
                                partner.send();
                            }
                        }
                        """));
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(8, 15, 21);
    }

    @Test
    public void defaultAnswersAndExplicitRealAnswersAreDifferent() {
        List<Violation> findings = RuleTests.checkProject(new TransactionalHttpCallRule(), Map.of(
                "src/main/java/Partner.java", PARTNER,
                "src/test/java/PartnerTest.java", """
                        @SpringBootTest class PartnerTest {
                            @Mock(answer = Answers.RETURNS_DEEP_STUBS) Partner stub;
                            @MockitoBean(answers = Answers.CALLS_REAL_METHODS) Partner live;
                            @Test @Transactional public void run() {
                                stub.send();
                                live.send();
                            }
                        }
                        """));
        assertThat(findings).extracting(Violation::line).containsExactly(6);
    }

    @Test
    public void testTransactionsStartEndAndRollbackAreIndependentOfServicePropagation() {
        List<SourceFile> project = RuleTests.project(Map.of(
                "src/main/java/Partner.java", PARTNER,
                "src/test/java/RepositoryTest.java", """
                        @DataJpaTest class RepositoryTest {
                            Partner live;
                            @Test public void active() {
                                live.send();
                                TestTransaction.flagForCommit();
                                live.send();
                                TestTransaction.end();
                                live.send();
                                TestTransaction.start();
                                live.send();
                            }
                            @Test @Transactional(propagation = Propagation.NOT_SUPPORTED)
                            public void outside() { live.send(); }
                            @Test @Rollback(value = false) public void committed() { live.send(); }
                        }
                        """));
        assertThat(TestTransactions.completion(method(project, "active")))
                .isEqualTo(TestTransactions.Completion.PROGRAMMATIC);
        assertThat(TestTransactions.completion(method(project, "outside")))
                .isEqualTo(TestTransactions.Completion.APPLICATION);
        assertThat(TestTransactions.completion(method(project, "committed")))
                .isEqualTo(TestTransactions.Completion.COMMIT);
        assertThat(new TransactionalHttpCallRule().checkProject(project))
                .extracting(Violation::line).containsExactlyInAnyOrder(4, 6, 10, 14);
    }

    @Test
    public void inheritedAndComposedTestAnnotationsWorkWithoutAPublicMethod() {
        List<SourceFile> project = RuleTests.project(Map.of(
                "src/main/java/Partner.java", PARTNER,
                "src/test/java/IntegrationTest.java", """
                        @SpringBootTest @Transactional @interface DbIntegration {}
                        @Rollback(false) @interface PersistRows {}
                        @DbIntegration class Parent {}
                        class IntegrationTest extends Parent {
                            Partner live;
                            @Test @PersistRows protected void commitRows() { live.send(); }
                        }
                        @SpringBootTest class Plain {
                            Partner live;
                            @Test public void outside() { live.send(); }
                        }
                        """));
        assertThat(TestTransactions.completion(method(project, "commitRows")))
                .isEqualTo(TestTransactions.Completion.COMMIT);
        assertThat(TestTransactions.completion(method(project, "outside")))
                .isEqualTo(TestTransactions.Completion.APPLICATION);
        assertThat(new TransactionalHttpCallRule().checkProject(project))
                .extracting(Violation::line).containsExactly(6);
    }

    @Test
    public void testContextCompletionIsDistinctFromServiceInterceptor() {
        List<SourceFile> project = RuleTests.project(Map.of(
                "src/test/java/Base.java", "@SpringBootTest @Commit class Base {}",
                "src/test/java/ServiceTest.java", """
                        import java.io.IOException;
                        class ServiceTest extends Base {
                            @Transactional @Test @Rollback public void rolledBack() throws IOException { throw new IOException(); }
                            @javax.transaction.Transactional @Test public void committed() throws IOException { throw new IOException(); }
                            @Transactional @Test @Rollback(false) public void commit() throws IOException { throw new IOException(); }
                            @Transactional @Test public void program() throws IOException {
                                TestTransaction.flagForRollback();
                                throw new IOException();
                            }
                            @Transactional public void service() throws IOException { throw new IOException(); }
                        }
                        """));
        assertThat(TestTransactions.completion(method(project, "rolledBack"))).isEqualTo(TestTransactions.Completion.ROLLBACK);
        assertThat(TestTransactions.completion(method(project, "committed"))).isEqualTo(TestTransactions.Completion.COMMIT);
        assertThat(TestTransactions.completion(method(project, "commit"))).isEqualTo(TestTransactions.Completion.COMMIT);
        assertThat(TestTransactions.completion(method(project, "program"))).isEqualTo(TestTransactions.Completion.PROGRAMMATIC);
        assertThat(project.stream().flatMap(source ->
                new TransactionalRollbackForCheckedExceptionRule().check(source).stream()))
                .extracting(Violation::line).containsExactly(10);
    }

    @Test
    public void separatesCheckedExitContractCatchAndRethrow() {
        String source = """
                import java.io.IOException;
                class Transfers {
                    @Transactional public int local() throws IOException { return 42; }
                    @Transactional public void write() throws IOException { throw new IOException(); }
                    @Transactional public void caught() throws IOException {
                        try { write(); } catch (IOException ignored) { return; }
                    }
                    @Transactional public void indirect() throws IOException { write(); }
                    @Transactional(rollbackFor = IOException.class) public void guarded() throws IOException { write(); }
                    @Transactional public void rethrown() throws IOException {
                        try { write(); } catch (IOException ex) { throw ex; }
                    }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalRollbackForCheckedExceptionRule(), source))
                .containsExactly(4, 8, 10);
    }

    @Test
    public void followsTransactionTemplateAndStopsAtDeferredTasksAndCommit() {
        String source = """
                class Service {
                    TransactionTemplate tx;
                    Partner partner;
                    Executor executor;
                    public void run(Connection one, Connection two) {
                        partner.send();
                        tx.execute(status -> partner.send());
                        tx.executeWithoutResult(status -> work());
                        tx.executeWithoutResult(status -> executor.execute(() -> partner.send()));
                        partner.send();
                        one.setAutoCommit(false);
                        two.commit();
                        partner.send();
                        one.commit();
                        partner.send();
                    }
                    private void work() { partner.send(); }
                    @Transactional(propagation = Propagation.SUPPORTS) public void maybe() { partner.send(); }
                    @Transactional(propagation = Propagation.NEVER) public void never() { partner.send(); }
                }
                """;
        List<Violation> findings = RuleTests.checkProject(new TransactionalHttpCallRule(),
                Map.of("Partner.java", PARTNER, "Service.java", source));
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(7, 8, 13, 18);
        assertThat(findings).filteredOn(item -> item.line() == 18).singleElement().satisfies(item -> {
            assertThat(item.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(item.message()).contains("SUPPORTS");
        });
        assertThat(findings).filteredOn(item -> item.line() == 7).singleElement()
                .satisfies(item -> assertThat(item.message()).doesNotContain("@Transactional"));
    }

    @Test
    public void templatePropagationIsLocalToReceiverBranchAndTimeOfExecution() {
        String source = """
                class Payments {
                    TransactionTemplate tx;
                    TransactionTemplate other;
                    Partner partner;
                    public void run(boolean flag) {
                        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
                        tx.executeWithoutResult(status -> partner.send());
                        other.executeWithoutResult(status -> partner.send());
                        tx.setPropagationBehaviorName("PROPAGATION_SUPPORTS");
                        tx.executeWithoutResult(status -> partner.send());
                        tx.setPropagationBehavior(PROPAGATION_REQUIRED);
                        if (flag) { tx.setPropagationBehavior(PROPAGATION_NEVER); }
                        tx.executeWithoutResult(status -> partner.send());
                        tx.setPropagationBehavior(PROPAGATION_REQUIRES_NEW);
                        tx.executeWithoutResult(status -> partner.send());
                    }
                    @Transactional public void nested() {
                        other.setPropagationBehavior(PROPAGATION_SUPPORTS);
                        tx.setPropagationBehavior(PROPAGATION_NOT_SUPPORTED);
                        tx.executeWithoutResult(s -> other.executeWithoutResult(t -> partner.send()));
                        other.executeWithoutResult(s -> partner.send());
                    }
                }
                """;
        List<Violation> findings = RuleTests.checkProject(new TransactionalHttpCallRule(),
                Map.of("Partner.java", PARTNER, "Payments.java", source));
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(8, 10, 13, 15, 21);
        assertThat(findings).filteredOn(item -> item.confidence() == Confidence.SUSPICION)
                .extracting(Violation::line).containsExactlyInAnyOrder(10, 13);
    }

    @Test
    public void distinguishesRepositoryFormattingFromJdbcExecutionAndUnresolvedQuery() {
        String source = """
                @Repository class InvoiceRepository {
                    JdbcTemplate jdbc;
                    public String format(int id) { return Integer.toString(id); }
                    public String name(int id) { return format(id); }
                    public int count(int id) { return jdbc.queryForObject("select count(*) from bills where id = ?", Integer.class, id); }
                }
                class Display {
                    InvoiceRepository repository;
                    JpaRepository other;
                    public void render(List<Integer> ids) {
                        for (int id : ids) {
                            repository.name(id);
                            repository.count(id);
                            other.findById(id);
                        }
                        ids.stream().map(repository::format).toList();
                    }
                }
                """;
        List<SourceFile> project = RuleTests.project(Map.of("Display.java", source));
        MethodEffects effects = CallGraph.of(project).operations().effects();
        assertThat(effects.of(method(project, "name"))).isEmpty();
        assertThat(effects.of(method(project, "count"))).containsExactly(MethodEffects.Effect.DATABASE);
        assertThat(new RepositoryCallInLoopRule().checkProject(project))
                .extracting(Violation::line).containsExactlyInAnyOrder(13, 14);
    }

    private static MethodDeclaration method(List<SourceFile> project, String name) {
        return project.stream().flatMap(source -> source.nodesOf(MethodDeclaration.class).stream())
                .filter(method -> method.getNameAsString().equals(name)).findFirst().orElseThrow();
    }
}
