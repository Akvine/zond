package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.yaml.snakeyaml.Yaml;

import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.printers.HtmlPrinter;
import ru.akvine.zond.printers.MarkdownPrinter;
import ru.akvine.zond.printers.SarifPrinter;
import ru.akvine.zond.rules.concurrency.UnorderedSharedAccessRule;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.ClosedHibernateSessionRule;
import ru.akvine.zond.rules.logical.DivisionByZeroRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

class ErrorPathTest {
    private final RuleSettings enabled = new RuleSettings(
            new MockEnvironment().withProperty("zond.report.explain-paths", "true"));

    @Test
    public void tracesCallsAndBranchesAcrossFilesOnlyWhenEnabled() {
        List<SourceFile> sources = RuleTests.project(Map.of(
                "Caller.java", """
                class Caller {
                    static int run(boolean use) {
                        if (use) return Service.forward(0);
                        return 1;
                    }
                }
                """,
                "Service.java", """
                class Service {
                    static int forward(int x) { return divide(x); }
                    static int divide(int x) { return 12/x; }
                }
                """));
        DivisionByZeroRule rule = new DivisionByZeroRule();
        Violation before = rule.checkProject(sources).getFirst();
        assertThat(before.steps()).isEmpty();
        assertThat(before.reportMessage()).isEqualTo(before.message());
        assertThat(new SarifPrinter(null).render(result(before))).doesNotContain("codeFlows");
        rule.setSettings(enabled);
        Violation after = rule.checkProject(sources).getFirst();
        assertThat(after.withSteps(List.of())).isEqualTo(before);
        assertThat(after.steps()).extracting(s -> s.file() + ":" + s.line())
                .containsSubsequence("Caller.java:3","Caller.java:3","Service.java:2","Service.java:3");
        assertThat(after.reportMessage()).contains("условие «use» истинно", "вызов forward()", "Service.divide");
        assertThat(new HtmlPrinter(null).render(result(after))).contains("<details>", "Путь ошибки");
        assertThat(new MarkdownPrinter(null).render(result(after))).contains("Service.java:3");
        String sarif = new SarifPrinter(null).render(result(after));
        assertThat(new Yaml().<Map<?,?>>load(sarif)).isNotNull();
        assertThat(sarif).contains("codeFlows", "threadFlows", "Service.java");
    }

    @Test
    public void recordsValueOriginAndPreservesLocationOnDemotion() {
        AlwaysNullDereferenceRule rule = new AlwaysNullDereferenceRule();
        rule.setSettings(enabled);
        Violation found = RuleTests.check(rule, """
                class Sample {
                    void run() {
                        String s=null;
                        s.length();
                    }
                }
                """).getFirst().withConfidence(Confidence.SUSPICION);
        assertThat(found.steps()).extracting(Violation.Step::line).containsExactly(3,4);
    }

    @Test
    public void explainsDetachmentInAnotherFileAndSeparatesConcurrentTasks() {
        List<SourceFile> sources = RuleTests.project(Map.of(
                "Repo.java", """
                class Order { @OneToMany List<Item> items; }
                class Repo {
                    Order load(Session s) {
                        Order order=s.find(Order.class, 1);
                        s.close();
                        return order;
                    }
                }
                """, "Caller.java", """
                class Caller {
                    Repo repo;
                    void use(Session s) {
                        Order order=repo.load(s);
                        order.getItems().size();
                    }
                }
                """));
        ClosedHibernateSessionRule rule = new ClosedHibernateSessionRule();
        rule.setSettings(enabled);
        Violation found = rule.checkContext(new ScanContext(Path.of("."), sources, List.of(), List.of())).getFirst();
        assertThat(found.steps()).extracting(s -> s.file() + ":" + s.line())
                .containsExactly("Caller.java:4","Repo.java:4","Repo.java:5","Caller.java:4","Caller.java:5");
        UnorderedSharedAccessRule race = new UnorderedSharedAccessRule();
        race.setSettings(enabled);
        Violation issue = RuleTests.check(race, """
                class Work {
                    int n;
                    void run(ExecutorService pool) {
                        pool.execute(() -> n=1);
                        pool.execute(() -> use(n));
                    }
                }
                """).getFirst();
        assertThat(issue.steps()).extracting(Violation.Step::task).containsExactly(0,1,0,2);
        String sarif = new SarifPrinter(null).render(result(issue));
        assertThat(sarif).contains("threadFlows", "запись", "чтение");
    }

    private ScanResult result(Violation v) {
        return new ScanResult(Path.of("."), 2, 1, 0, List.of(v), 0, false, List.of());
    }
}
