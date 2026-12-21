package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.performance.MissingReadOnlyTransactionRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class NetworkLoopPrecisionTest {
    @Test
    public void onlyExcludeBranchWithProvablyAbsentData() {
        String example = """
                @Data @Accessors(chain = true)
                class Change { private String name; private String mode; }
                class Target {
                    private RestTemplate rest;
                    public void update(Change value) {
                        if (value.getName() != null && value.getMode() != null) {
                            rest.postForEntity("/push", value, String.class);
                        }
                    }
                }
                class Caller {
                    private Target target;
                    public void apply(List<String> names) {
                        for (String name : names) {
                            Change entry = new Change().setName(name);
                            target.update(entry);
                        }
                    }
                }
                """;
        HttpCallInLoopRule rule = new HttpCallInLoopRule();
        assertThat(RuleTests.lines(rule, example)).isEmpty();
        assertThat(RuleTests.lines(rule, example.replace("setName(name);", "setName(name).setMode(name);"))).containsExactly(16);
        assertThat(RuleTests.lines(rule, example.replace("target.update", "configure(entry); target.update"))).containsExactly(16);
        assertThat(RuleTests.lines(rule, example.replace("String mode;", "String mode = \"on\";"))).containsExactly(16);
        String repeated = example.replace("if (value", "for (int i = 0; i < 2; i++) { if (value")
                .replace("String.class);", "String.class); } value.setMode(\"on\");");
        assertThat(RuleTests.lines(rule, repeated)).contains(16);
        assertThat(RuleTests.lines(rule, example.replace("&&", "||"))).containsExactly(16);
        assertThat(RuleTests.lines(rule, example.replace("if (value", "value.setMode(\"on\"); if (value"))).containsExactly(16);
        assertThat(RuleTests.lines(rule, example.replace("if (value", "rest.getForObject(\"/check\", String.class); if (value")))
                .containsExactly(16);
    }

    @Test
    public void keepsAdjacentIndividualCallsWhenPostingChunksOrSchedulingTasks() {
        String example = """
                class Sender {
                    private RestTemplate rest;
                    private ExecutorService executor;
                    public void run(List<Long> ids) {
                        for (int i = 0; i < ids.size(); i += 50) {
                            List<Long> chunk = ids.subList(i, Math.min(i + 50, ids.size()));
                            rest.postForEntity("/bulk", chunk, String.class);
                            rest.getForObject("/check/" + ids.get(i), String.class);
                        }
                        for (Long id : ids) {
                            Callable<String> task = () -> rest.getForObject("/deferred/" + id, String.class);
                            tasks.add(task);
                            executor.submit(() -> rest.getForObject("/async/" + id, String.class));
                        }
                    }
                }
                """;
        List<Violation> issues = RuleTests.check(new HttpCallInLoopRule(), example);
        assertThat(issues).extracting(Violation::line).containsExactly(8, 13);
        assertThat(issues.getLast().message()).contains("исполнителю");
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), example.replace("tasks.add(task);", "task.call();")))
                .contains(11);
        String delegate = example.replace("tasks.add(task);", "execute(task);")
                .replace("private RestTemplate rest;", "private RestTemplate rest; private void execute(Callable<String> c) { c.call(); }");
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), delegate)).contains(11);
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), example.replace("i += 50", "i += 1")))
                .contains(7);
    }

    @Test
    public void mockServerMustBeBoundToTheServiceUnderTest() {
        String example = """
                class Service {
                    private RestTemplate rest;
                    public void fetch() { rest.getForObject("/price", String.class); }
                }
                class ServiceTest {
                    private Service service;
                    private Service other;
                    @Test public void failed() {
                        for (int i = 0; i < 5; i++) {
                            MockRestServiceServer.bindTo(ReflectionTestUtils.getField(service, "rest")).build();
                            assertThatThrownBy(() -> service.fetch()).isInstanceOf(Exception.class);
                        }
                    }
                }
                """;
        HttpCallInLoopRule rule = new HttpCallInLoopRule();
        assertThat(RuleTests.lines(rule, example)).isEmpty();
        assertThat(RuleTests.lines(rule, example.replace("getField(service", "getField(other"))).containsExactly(11);
        assertThat(RuleTests.lines(rule, example.replace("\"rest\"", "\"backup\""))).containsExactly(11);
        assertThat(RuleTests.lines(rule, example.replace(".build()", ""))).containsExactly(11);
        String mixed = example.replace("private RestTemplate rest;", "private RestTemplate rest, live;")
                .replace("String.class);", "String.class); live.getForObject(\"/live\", String.class);");
        assertThat(RuleTests.lines(rule, mixed)).containsExactly(11);
    }

    @Test
    public void injectedTestHandlerHasNoNetworkEvenWhenAnotherImplementationUsesHttp() {
        Map<String, String> sources = Map.of("Relay.java", """
                interface Handler { void handle(); }
                class Live implements Handler {
                    private RestTemplate rest;
                    public void handle() { rest.getForObject("/price", String.class); }
                }
                class Relay {
                    private Handler handler;
                    public Relay(Handler handler) { this.handler = handler; }
                    public void process() { handler.handle(); }
                }
                """, "src/test/java/RetryTest.java", """
                class RetryTest {
                    private Handler stub() {
                        return new Handler() {
                            public void handle() { throw new IllegalStateException(); }
                        };
                    }
                    private Relay make(Handler arg) { return new Relay(arg); }
                    @Test public void retry() {
                        Relay fake = make(stub());
                        Relay real = make(new Live());
                        for (int i = 0; i < 5; i++) {
                            fake.process();
                            real.process();
                        }
                    }
                }
                """);
        assertThat(RuleTests.checkProject(new HttpCallInLoopRule(), sources)).extracting(Violation::line).containsExactly(13);
        String tests = "src/test/java/RetryTest.java";
        Map<String, String> ignored = Map.of("Relay.java", sources.get("Relay.java"), tests,
                sources.get(tests).replace("new Relay(arg)", "new Relay(new Live())"));
        assertThat(RuleTests.checkProject(new HttpCallInLoopRule(), ignored)).extracting(Violation::line).containsExactly(12, 13);
    }

    @Test
    public void updateMethodReferenceIsAWriteEvenWhenQueriesAlsoRead() {
        String sample = """
                @Service class Updater {
                    private OrderRepository orderRepository;
                    @Transactional public void run(List<Query> changes) {
                        orderRepository.findAll();
                        changes.forEach(Query::executeUpdate);
                    }
                }
                """;
        MissingReadOnlyTransactionRule rule = new MissingReadOnlyTransactionRule();
        assertThat(RuleTests.lines(rule, sample)).isEmpty();
        assertThat(RuleTests.lines(rule, sample.replace("Query::executeUpdate", "Query::getResultList"))).containsExactly(3);
        assertThat(RuleTests.lines(rule, sample.replace("Query::executeUpdate", "orderRepository::save"))).isEmpty();
    }
}
