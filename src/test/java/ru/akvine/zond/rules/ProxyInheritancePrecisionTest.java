package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.TransactionalSelfInvocationRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ProxyInheritancePrecisionTest {
    private final TransactionalSelfInvocationRule rule = new TransactionalSelfInvocationRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "save();", "super.save();", "this.save();", "Base me=this; me.save();",
            "Child me=this; me.save();", "Runnable task=super::save; task.run();",
            "Runnable task=this::save; task.run();"
    })
    public void linksToTheSelectedOverloadInAParentFile(String action) {
        List<SourceFile> project = RuleTests.project(Map.of(
                "Base.java", """
                        class Base {
                            @Transactional public void save() {}
                            public void save(int number) {}
                        }
                        """,
                "Child.java", """
                        class Child extends Base {
                            public void save(String value) {}
                            public void run() {
                                save(5);
                                save("text");
                                ACTION
                            }
                        }
                        """.replace("ACTION", action)));
        assertThat(rule.checkProject(project)).singleElement().satisfies(issue -> assertThat(issue.steps()).isEmpty());
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(rule.checkProject(project)).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(6);
            assertThat(issue.steps()).extracting(Violation.Step::file).containsExactly(Path.of("Child.java"), Path.of("Base.java"));
            assertThat(issue.steps()).extracting(Violation.Step::line).containsExactly(6, 2);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"save();", "this.save();", "Task.super.save();", "Runnable job=Task.super::save; job.run();"})
    public void handlesDefaultMethods(String action) {
        String body = """
                interface Task {
                    @Transactional default void save() {}
                }
                class Child implements Task {
                    public void run() { ACTION }
                }
                """.replace("ACTION", action);
        assertThat(RuleTests.lines(rule, body)).containsExactly(5);
    }

    @Test
    public void respectsOverridesPrivateMethodsAndInjectedInstances() {
        String body = """
                class Base {
                    @Transactional public void save() {}
                    @Transactional private void local() {}
                    @Transactional public static void global() {}
                }
                class Child extends Base {
                    @Transactional(propagation=Propagation.SUPPORTS) public void save() {}
                    public void local() {}
                    public void run(Base other) {
                        this.save();
                        other.save();
                        local();
                        global();
                        super.save();
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, body)).containsExactly(14);
    }

    @Test
    public void cannotInheritPackagePrivateAdviceFromAnotherPackage() {
        List<SourceFile> project = RuleTests.project(Map.of(
                "p/Parent.java", "package p; public class Parent { @Transactional void save() {} }",
                "q/Child.java", "package q; import p.Parent; class Child extends Parent { public void run() { save(); } }"
        ));
        assertThat(rule.checkProject(project)).isEmpty();
    }

    @Test
    public void sequentialMappingKeepsTheTransactionDeclaredByTheEntryInterface() {
        String body = """
                interface Orders {
                    @Transactional Order save(Item item);
                    @Transactional List<Order> findAll(List<Item> items);
                }
                class OrderService implements Orders {
                    public Order save(Item item) { return repository.save(item); }
                    public List<Order> findAll(List<Item> items) {
                        return items.stream().map(this::convert).toList();
                    }
                    private Order convert(Item item) {
                        if (missing(item)) { return save(item); }
                        return find(item);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, body)).isEmpty();
        assertThat(RuleTests.lines(rule, body.replace("@Transactional List", "List"))).containsExactly(11);
    }
}
