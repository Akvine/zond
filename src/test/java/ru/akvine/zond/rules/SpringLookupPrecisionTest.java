package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.ManualBeanLookupRule;

public class SpringLookupPrecisionTest {
    private static final String LISTENER = """
            package app;
            import org.springframework.context.ApplicationContext;
            import org.springframework.context.ApplicationListener;
            import org.springframework.context.event.ContextRefreshedEvent;
            import static app.Catalog.discover;
            class Listener implements ApplicationListener<ContextRefreshedEvent> {
                private ApplicationContext context;
                @Override public void onApplicationEvent(ContextRefreshedEvent event) { initialize(); }
                private void initialize() { discover(context); }
            }
            """;
    private static final String CATALOG = """
            package app;
            import org.springframework.context.ApplicationContext;
            public class Catalog {
                public static void discover(ApplicationContext context) {
                    index(context.getBeansOfType(Handler.class).values());
                    index(context.getBeansWithAnnotation(Feature.class).values());
                    context.getBean(Bootstrap.class).start();
                }
            }
            """;

    public List<String> problems(String listener, String catalog) {
        return RuleTests.checkProject(new ManualBeanLookupRule(),
                Map.of("app/Listener.java", listener, "app/Catalog.java", catalog))
                .stream().map(Violation::message).toList();
    }

    @Test
    public void followsDelegationFromRefreshButStillReportsSingleServiceLookups() {
        assertThat(problems(LISTENER, CATALOG)).singleElement().asString().contains("Bootstrap.class");
    }

    @Test
    public void preservesOrdinaryCallsToASharedHelper() {
        String shared = LISTENER.replace("private void initialize()",
                "public void serve() { initialize(); } private void initialize()");
        assertThat(problems(shared, CATALOG)).hasSize(3);
        assertThat(problems(LISTENER.replace("org.springframework.context.event.", "custom."), CATALOG)).hasSize(3);
        assertThat(problems(LISTENER.replace("org.springframework.context.ApplicationListener", "app.ApplicationListener"),
                CATALOG)).hasSize(3);
    }

    @Test
    public void recognizesLocalBeanDefinitionReadersWithoutIgnoringTheApplicationContainer() {
        String code = """
                import org.springframework.beans.factory.support.DefaultListableBeanFactory;
                import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
                class Reader {
                    private ApplicationContext context;
                    public void load() {
                        DefaultListableBeanFactory local = new DefaultListableBeanFactory();
                        XmlBeanDefinitionReader reader = new XmlBeanDefinitionReader(local);
                        reader.loadBeanDefinitions(resource);
                        local.getBeansOfType(Code.class, true, false);
                        context.getBeansOfType(Code.class);
                    }
                }
                """;
        assertThat(RuleTests.check(new ManualBeanLookupRule(), code))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("context.getBeansOfType"));
        assertThat(RuleTests.check(new ManualBeanLookupRule(), code.replace("reader.loadBeanDefinitions(resource);", "")))
                .hasSize(2);
    }

    @Test
    public void delegatesOnlyTheFrameworkLookupContract() {
        String source = """
                import org.springframework.jdbc.datasource.lookup.DataSourceLookup;
                import org.springframework.beans.factory.BeanFactory;
                import org.springframework.beans.factory.BeanFactoryAware;
                import javax.sql.DataSource;
                class Resolver implements DataSourceLookup, BeanFactoryAware {
                    private BeanFactory factory;
                    public DataSource getDataSource(String name) {
                        factory.getBean(Audit.class).log();
                        return factory.getBean(name, DataSource.class);
                    }
                    public DataSource fixed() { return factory.getBean("primary", DataSource.class); }
                }
                """;
        assertThat(RuleTests.check(new ManualBeanLookupRule(), source))
                .extracting(Violation::line).containsExactly(8, 11);
        assertThat(RuleTests.check(new ManualBeanLookupRule(),
                source.replace("org.springframework.jdbc.datasource.lookup", "app")))
                .hasSize(3);
    }

    @Test
    public void ordinaryTypesNamedLikeContainersAndArbitraryStaticMethodsDoNotMatch() {
        assertThat(RuleTests.check(new ManualBeanLookupRule(), """
                class ApplicationContext { Object getBean(String name) { return null; } }
                class Fixture { public static Object getBean(String key) { return null; } }
                class Client {
                    private ApplicationContext context;
                    public void run() { context.getBean("x"); Fixture.getBean("y"); }
                }
                """)).isEmpty();
    }

    @Test
    public void doesNotTrustAmbiguousRefreshPathsOrARepeatedBusinessCallback() {
        assertThat(problems(LISTENER.replace("private void initialize()", "@Scheduled public void initialize()"),
                CATALOG)).hasSize(3);
        assertThat(problems(LISTENER.replace(" { discover(context); }",
                " { discover(context); initialize(); }"), CATALOG)).hasSize(3);
    }
}
