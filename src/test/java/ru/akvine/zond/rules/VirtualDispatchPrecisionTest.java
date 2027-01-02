package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.resources.TransactionalBlockingWaitRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class VirtualDispatchPrecisionTest {
    private static final String LISTENERS = """
            import java.util.*;
            interface Lifecycle { public void stop(); }
            interface Listener extends Lifecycle {
                public default void stop(Runnable task) { this.finish(); task.run(); }
                public default void finish() { stop(); }
            }
            interface QueueListener extends Listener {}
            class Quiet implements QueueListener {
                public void stop() {}
            }
            class Other implements Listener {
                RestTemplate client;
                ItemRepository repository;
                public void stop() {
                    client.getForObject("/items/42", String.class);
                    repository.findById(42);
                }
            }
            %s
            class Registry {
                public void close(List<%s> listeners) {
                    for (%2$s item : listeners) { item.stop(() -> {}); }
                }
            }
            """;

    public void verify(String source, boolean expensive) {
        for (Rule rule : new Rule[]{new RepositoryCallInLoopRule(), new HttpCallInLoopRule()}) {
            assertThat(RuleTests.lines(rule, source)).as(rule.code()).hasSize(expensive ? 1 : 0);
        }
    }

    @Test
    public void defaultMethodRetainsReceiverAcrossSeveralImplicitCalls() {
        verify(LISTENERS.formatted("", "QueueListener"), false);
        verify(LISTENERS.formatted("", "Quiet"), false);
        verify(LISTENERS.formatted("", "Listener"), true);
        verify(LISTENERS.formatted("", "Other"), true);
    }

    @Test
    public void subclassCanInheritTheImplementationFromADifferentInterface() {
        verify(LISTENERS.formatted("class Both extends Other implements QueueListener {}", "QueueListener"), true);
    }

    @Test
    public void anotherInstanceDoesNotInheritAnUnrelatedReceiverConstraint() {
        String source = LISTENERS.formatted("", "QueueListener")
                .replace("this.finish();", "Listener next = other(); next.finish();")
                .replace("public default void finish", "public Listener other(); public default void finish")
                .replace("public void stop() {", "public Listener other() { return new Other(); } public void stop() {");
        verify(source, true);
    }

    public TransactionalBlockingWaitRule waitRule() {
        TransactionalBlockingWaitRule rule = new TransactionalBlockingWaitRule();
        rule.setSettings(RuleSettings.of(Map.of("jr-517.max-call-depth", "9")));
        return rule;
    }

    private static final String TRANSACTIONS = """
            import java.util.concurrent.*;
            interface Manager { public void begin() throws Exception; }
            abstract class Base implements Manager {
                public final void begin() throws Exception { launch(); }
                private void launch() throws Exception { this.start(); }
                public abstract void start() throws Exception;
            }
            class Local extends Base { public void start() {} }
            class Distant extends Base {
                Future<String> reply;
                public void start() throws Exception { reply.get(); }
            }
            interface Operations {
                public default void run() throws Exception { execute(); }
                public void execute() throws Exception;
            }
            class Settings {
                private int level;
                public final void setLevel(int level) {
                    if (level < 0) { throw new IllegalStateException(); }
                    this.level = level;
                }
            }
            class Wrapper extends Settings implements Operations {
                private Manager manager;
                public Wrapper(Manager value) { this.manager = value; }
                public void replace(Manager newValue) { manager = newValue; }
                public void execute() throws Exception { this.manager.begin(); }
            }
            class Service {
                public Local create() { return new Local(); }
                @Transactional public void save(Manager unknown) throws Exception {
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "new Wrapper(new Local()).run();",
            "Local local = create(); Wrapper job = new Wrapper(local); job.run();",
            "Local local = create(); Wrapper job = new Wrapper(local); job.setLevel(3); job.execute();",
            "Manager local = new Local(); Wrapper job = new Wrapper(local); job.setLevel(3); job.run();",
            "Manager local = new Local(); new Wrapper(local).execute();",
            "Base local = new Local(); local.begin();"})
    public void contextIncludesConstructorArgumentsAndTemplatedMethodDispatch(String execution) {
        assertThat(RuleTests.lines(waitRule(), TRANSACTIONS.formatted(execution))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "new Wrapper(new Distant()).run();",
            "new Wrapper(unknown).run();",
            "Wrapper job = new Wrapper(new Local()); job.replace(new Distant()); job.run();",
            "Wrapper job = new Wrapper(new Local()); Wrapper alias = job; alias.replace(unknown); job.execute();",
            "Wrapper job = new Wrapper(new Local()); job = new Wrapper(unknown); job.run();",
            "new Wrapper(new Local()).run(); new Wrapper(new Distant()).run();",
            "Base remote = new Distant(); remote.begin();"})
    public void unknownOrMutatedFieldsRetainPossibleEffects(String execution) {
        assertThat(RuleTests.lines(waitRule(), TRANSACTIONS.formatted(execution))).hasSize(1);
    }

    @Test
    public void fieldMayChangeInsideTheInvokedMethod() {
        String code = TRANSACTIONS.formatted("new Wrapper(new Local()).run();")
                .replace("this.manager.begin();", "replace(new Distant()); this.manager.begin();");
        assertThat(RuleTests.lines(waitRule(), code)).hasSize(1);
    }

    @Test
    public void anEscapeOnTheOtherExclusiveBranchDoesNotChangeTheManager() {
        String source = TRANSACTIONS.formatted("new Wrapper(new Local()).run();")
                .replace("interface Manager", "interface Special { public void alt(Wrapper job); } interface Manager")
                .replace("this.manager.begin();", """
                        if (this.manager instanceof Special special) {
                            special.alt(this);
                        } else {
                            this.manager.begin();
                        }
                        """);
        assertThat(RuleTests.lines(waitRule(), source)).isEmpty();
        assertThat(RuleTests.lines(waitRule(), source.replace("else {", "{"))).hasSize(1);
        assertThat(RuleTests.lines(waitRule(), source.replace("special.alt(this);", "this.manager = new Distant();")))
                .isEmpty();
        assertThat(RuleTests.lines(waitRule(), source.replace("this.manager.begin();", "this.manager = new Distant(); this.manager.begin();")))
                .hasSize(1);
    }

    @Test
    public void aDeferredCallbackCannotReplaceAManagerAlreadySelectedByTheCaller() {
        String code = TRANSACTIONS.replace("interface Manager", """
                        abstract class Work { public abstract void accept() throws Exception; }
                        interface Manager""")
                .replace("public void execute() throws Exception { this.manager.begin(); }", """
                        public void execute() throws Exception { this.manager.begin(); }
                        public void dispatch(Work task) throws Exception { this.manager.begin(); task.accept(); }
                        public void post(Runnable task) throws Exception { this.manager.begin(); task.run(); }
                        """)
                .formatted("""
                        Wrapper job = new Wrapper(new Local());
                        job.dispatch(new Work() {
                            public void accept() throws Exception { job.replace(new Distant()); }
                        });
                        """);
        assertThat(RuleTests.lines(waitRule(), code)).isEmpty();
        assertThat(RuleTests.lines(waitRule(), code.replace("this.manager.begin(); task.accept();",
                "task.accept(); this.manager.begin();"))).hasSize(1);
        assertThat(RuleTests.lines(waitRule(), code.replace("new Wrapper(new Local())", "new Wrapper(new Distant())")))
                .hasSize(1);
        String lambda = code.substring(0, code.indexOf("job.dispatch(new Work()"))
                + "job.post(() -> job.replace(new Distant())); } }";
        assertThat(RuleTests.lines(waitRule(), lambda)).isEmpty();
        assertThat(RuleTests.lines(waitRule(), lambda.replace("this.manager.begin(); task.run();",
                "task.run(); this.manager.begin();"))).hasSize(1);
        assertThat(RuleTests.lines(waitRule(), lambda.replace("job.post(() -> job.replace(new Distant()));",
                "for (int i = 0; i < 2; i++) { job.post(() -> job.replace(new Distant())); }"))).hasSize(1);
    }
}
