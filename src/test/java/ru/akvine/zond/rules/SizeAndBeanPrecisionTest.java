package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.logical.BeanMethodCallOutsideConfigurationRule;
import ru.akvine.zond.rules.logical.DivisionBySizeRule;
import ru.akvine.zond.rules.logical.PrototypeInSingletonRule;
import ru.akvine.zond.rules.logical.RetryableWithoutRecoverRule;

import static org.assertj.core.api.Assertions.assertThat;

public class SizeAndBeanPrecisionTest {
    @Test
    public void foreachRequiresANonemptySourceUnlessTheSourceCanChange() {
        String source = """
                class Progress {
                    void run(List<Item> items, List<Item> other) {
                        for (Item item : items) { use(100 / items.size()); }
                        for (Item item : items) { use(100 / other.size()); }
                        for (Item item : items) { items.clear(); use(100 / items.size()); }
                        if (items.isEmpty()) { use(10 / items.size()); }
                        int n = items.size();
                        if (n == 0) { use(10 / n); }
                        if (n > 0) { use(10 / n); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new DivisionBySizeRule(), source)).containsExactly(4, 5, 6, 8);
    }

    @Test
    public void provesThePropertyAcrossAllEnumValues() {
        String source = """
                import com.google.common.primitives.Chars;
                enum Group {
                    FIRST(Chars.asList("AB".toCharArray())), SECOND(Chars.asList("01".toCharArray()));
                    private final List<Character> members;
                    Group(List<Character> members) { this.members = members; }
                    List<Character> getMembers() { return members; }
                }
                class Shift {
                    int run(Group group, int n) {
                        int size = group.getMembers().size();
                        return n % size;
                    }
                }
                """;
        assertThat(RuleTests.check(new DivisionBySizeRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new DivisionBySizeRule(), source.replace("01", ""))).containsExactly(11);
        assertThat(RuleTests.lines(new DivisionBySizeRule(), source.replace("return members", "return load()")))
                .containsExactly(11);
        assertThat(RuleTests.lines(new DivisionBySizeRule(), source.replace("final List", "List"))).containsExactly(11);
    }

    @Test
    public void backgroundTaskProgressMayObserveALaterSize() {
        String source = """
                class Update extends BackgroundTask<Integer, Void> {
                    final List<Item> items;
                    void run(TaskLifeCycle<Integer> task) { items.forEach(item -> task.publish(1)); }
                    @Override void progress(List<Integer> changes) { use(1.0 / items.size()); }
                }
                """;
        assertThat(RuleTests.check(new DivisionBySizeRule(), source)).singleElement().satisfies(item -> {
            assertThat(item.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(item.message()).contains("прогресса");
        });
    }

    @Test
    public void beanCallsRespectSpringBootTestConfigurationsStaticMethodsAndOverloads() {
        String source = """
                @TestConfiguration
                class Beans {
                    @Bean A a() { return new A(); }
                    A a(int key) { return new A(); }
                    @Bean B b() { return new B(a(), a(42)); }
                }
                """;
        for (String annotation : new String[] {"TestConfiguration", "SpringBootConfiguration", "SpringBootApplication",
                "Configuration", "TestConfiguration(proxyBeanMethods = true)"}) {
            assertThat(RuleTests.check(new BeanMethodCallOutsideConfigurationRule(), source.replace("TestConfiguration", annotation)))
                    .isEmpty();
        }
        assertThat(RuleTests.lines(new BeanMethodCallOutsideConfigurationRule(),
                source.replace("TestConfiguration", "TestConfiguration(proxyBeanMethods=false)"))).containsExactly(5);
        assertThat(RuleTests.lines(new BeanMethodCallOutsideConfigurationRule(), source.replace("@Bean A", "@Bean static A")))
                .containsExactly(5);
    }

    @Test
    public void aProviderDoesNotProtectAnotherInjectionAndProxyModeNoIsNotAProxy() {
        String source = """
                @Component @Scope(value = "prototype", proxyMode = ScopedProxyMode.NO)
                class Task { int counter; }
                @Service class Runner {
                    Runner(ObjectProvider<Task> provider, List<Task> tasks) {}
                }
                """;
        assertThat(RuleTests.check(new PrototypeInSingletonRule(), source)).singleElement().satisfies(item -> {
            assertThat(item.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(item.message()).contains("Отложенное");
        });
        assertThat(RuleTests.check(new PrototypeInSingletonRule(), source.replace("Mode.NO", "Mode.TARGET_CLASS"))).isEmpty();
        assertThat(RuleTests.check(new PrototypeInSingletonRule(), source.replace(", List<Task> tasks", ""))).isEmpty();
        assertThat(RuleTests.check(new PrototypeInSingletonRule(), source.replace("List<Task> tasks", "@Lazy(false) Task task")))
                .hasSize(1);
        assertThat(RuleTests.check(new PrototypeInSingletonRule(), source.replace("List<Task> tasks", "@Lazy Task task"))).isEmpty();
    }

    @Test
    public void callerRecoveryIsAnExplicitAlternativeToLocalFallbacks() {
        assertThat(RuleTests.check(new RetryableWithoutRecoverRule(), "class Client { @Retryable void fetch() {} }"))
                .singleElement().satisfies(item -> assertThat(item.message()).contains("вызывающий код"));
    }
}
