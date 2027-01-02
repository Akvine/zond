package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ContainerDispatchPrecisionTest {
    private static final String FACTORIES = """
            import org.springframework.context.ApplicationContext;
            import org.springframework.beans.factory.FactoryBean;
            import java.util.*;
            @Component("resolver")
            class Resolver implements FactoryBean<Item> {
                ItemRepository repository;
                RestTemplate remote;
                public Item getObject() {
                    repository.findAll();
                    return remote.getForObject("/items", Item.class);
                }
                public boolean isSingleton() { return %s; }
            }
            @Service class Client {
                ApplicationContext context;
                public void run(List<Long> rows) {
                    for (Long row : rows) { context.getBean("%s"); }
                }
            }
            """;

    public void verify(String code, boolean repeated) {
        for (Rule rule : List.of(new RepositoryCallInLoopRule(), new HttpCallInLoopRule())) {
            assertThat(RuleTests.lines(rule, code)).as(rule.code()).hasSize(repeated ? 1 : 0);
        }
    }

    @Test
    public void distinguishesFactoryFromItsProducts() {
        verify(FACTORIES.formatted("true", "resolver"), false);
        verify(FACTORIES.formatted("false", "resolver"), true);
        verify(FACTORIES.formatted("false", "&resolver"), false);
        verify(FACTORIES.formatted("false", "other"), false);
        verify(FACTORIES.formatted("false", "resolver").replace("org.springframework.beans.factory.FactoryBean",
                "com.shop.FactoryBean"), false);
    }

    @Test
    public void namedPrototypeReturnedByAnAliasedFactoryCanBeReachedThroughAHelper() {
        String source = """
                import org.springframework.context.ApplicationContext;
                import java.util.List;
                class Offer {
                    CatalogRepository catalog;
                    RestTemplate remote;
                    public void fetch() { catalog.findAll(); remote.getForObject("/offers", String.class); }
                }
                @Configuration class LocalConfig {
                    @Bean(name={"special", "offer"}, initMethod="fetch") @Scope("prototype")
                    public Offer create() { return new Offer(); }
                }
                class Client {
                    ApplicationContext context;
                    private static final String BEAN = "offer";
                    public Object obtain() { return context.getBean(BEAN); }
                    public void run(List<String> users) {
                        for (String user : users) { obtain(); }
                    }
                }
                """;
        verify(source, true);
        verify(source.replace("prototype", "singleton"), false);
        verify(source.replace("BEAN = \"offer\"", "BEAN = \"create\""), false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"invokeInitMethods(dynamic)", "invokeInitMethods(new NoOp())"})
    public void dispatchThroughTheContainerRequiresABindingOrAKnownInstance(String invocation) {
        String source = """
                package org.springframework.beans.factory.support;
                interface InitializingBean { void afterPropertiesSet(); }
                class Startup implements InitializingBean {
                    ItemRepository repository;
                    RestTemplate remote;
                    public void afterPropertiesSet() {
                        repository.findAll();
                        remote.getForObject("/items", Item.class);
                    }
                }
                class NoOp implements InitializingBean {
                    public void afterPropertiesSet() {}
                }
                class Container {
                    public void invokeInitMethods(InitializingBean bean) { bean.afterPropertiesSet(); }
                    public void work(InitializingBean dynamic, long[] rows) {
                        for (long row : rows) { %s; }
                    }
                }
                """;
        verify(source.formatted(invocation), false);
        verify(source.formatted("invokeInitMethods(new Startup())"), true);
        String application = source.replace("org.springframework.beans.factory.support", "example.application");
        verify(application.formatted("invokeInitMethods(dynamic)"), true);
        verify(application.formatted("invokeInitMethods(new NoOp())"), false);
    }

    @Test
    public void destructionDuringFailedCreationDoesNotTargetEveryBean() {
        String code = """
                package org.springframework.beans.factory.support;
                interface DisposableBean { void destroy(); }
                class Memory implements DisposableBean {
                    public void destroy() {}
                }
                class Connection implements DisposableBean {
                    ItemRepository repository;
                    RestTemplate remote;
                    public void destroy() {
                        repository.findAll();
                        remote.getForObject("/items", Item.class);
                    }
                }
                class Container {
                    public void destroyBean(DisposableBean bean) { bean.destroy(); }
                    public void work(DisposableBean dynamic, long[] rows) {
                        for (long row : rows) { destroyBean(%s); }
                    }
                }
                """;
        verify(code.formatted("dynamic"), false);
        verify(code.formatted("new Memory()"), false);
        verify(code.formatted("new Connection()"), true);
        verify(code.formatted("dynamic").replace("org.springframework.beans.factory.support", "example.data"), true);
        verify(code.formatted("dynamic").replace("DisposableBean", "CustomCleanup"), true);
    }

    @Test
    public void patternRequiresBothTheOriginalTypeAndTheAdditionalContract() {
        String code = """
                interface Listener {}
                interface InitializingBean { void afterPropertiesSet(); }
                class Events implements Listener, InitializingBean {
                    public void afterPropertiesSet() {}
                }
                class Startup implements InitializingBean %s {
                    ItemRepository repository;
                    RestTemplate remote;
                    public void afterPropertiesSet() {
                        repository.findAll();
                        remote.getForObject("/startup", Item.class);
                    }
                }
                class Start {
                    public void initialize(Listener listener) {
                        if (listener instanceof InitializingBean init) { init.afterPropertiesSet(); }
                    }
                    public void start(Listener[] listeners) {
                        for (Listener listener : listeners) { initialize(listener); }
                    }
                }
                """;
        verify(code.formatted(""), false);
        verify(code.formatted(", Listener"), true);
        verify(code.formatted("") + "class Derived extends Startup implements Listener {}", true);
    }
}
