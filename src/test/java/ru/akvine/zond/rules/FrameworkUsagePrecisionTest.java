package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.ManualBeanLookupRule;
import ru.akvine.zond.rules.logical.EventListenerInTransactionRule;
import ru.akvine.zond.rules.resources.HttpClientWithoutTimeoutRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class FrameworkUsagePrecisionTest {
    @Test
    public void frameworkLifecycleIsSeparateFromUserEvents() {
        String code = """
                import org.springframework.boot.context.event.ApplicationStartedEvent;
                import org.springframework.security.authentication.event.LogoutSuccessEvent;
                class Startup {
                    @EventListener public void start(ApplicationStartedEvent event) { queue.publish(event); }
                    @EventListener public void exit(LogoutSuccessEvent event) { queue.publish(event); }
                    @EventListener public void pay(Payment event) { queue.publish(event); }
                    @EventListener public void custom(demo.ApplicationStartedEvent event) { queue.publish(event); }
                }
                """;
        List<Violation> findings = RuleTests.check(new EventListenerInTransactionRule(), code);
        assertThat(findings).extracting(Violation::line).containsExactly(6, 7);
        assertThat(findings).extracting(Violation::confidence).containsOnly(Confidence.SUSPICION);
    }

    @Test
    public void explicitTransactionalPublisherTakesPrecedenceOverFrameworkOrigin() {
        Map<String, String> files = Map.of("Publisher.java", """
                import org.springframework.context.event.ContextRefreshedEvent;
                class Publisher {
                    @Transactional public void send() {
                        events.publishEvent(new ContextRefreshedEvent(context));
                    }
                }
                """, "Startup.java", """
                import org.springframework.context.event.ContextRefreshedEvent;
                class Startup {
                    @EventListener public void start(ContextRefreshedEvent event) { queue.publish(event); }
                }
                """);
        assertThat(RuleTests.checkProject(new EventListenerInTransactionRule(), files))
                .extracting(Violation::confidence).containsExactly(Confidence.PROBABLE);
    }

    @Test
    public void registrationByAnnotationAtRefreshDoesNotExcuseUnrelatedLookups() {
        String code = """
                import org.springframework.context.event.ContextRefreshedEvent;
                class Registry {
                    private ApplicationContext context;
                    @EventListener public void init(ContextRefreshedEvent event) {
                        plugins.putAll(context.getBeansWithAnnotation(Plugin.class));
                        context.getBean(Launcher.class).start();
                    }
                    public Object lookup() { return context.getBeansWithAnnotation(Plugin.class); }
                    public Job job(String id) { return context.getBean(Job.class, id); }
                }
                """;
        List<Violation> findings = RuleTests.check(new ManualBeanLookupRule(), code);
        assertThat(findings).extracting(Violation::line).containsExactly(6, 8, 9);
        assertThat(findings.getLast().message()).contains("getObject(args)");
    }

    @Test
    public void entityLookupAdviceDoesNotSuggestAddingDependenciesToTheModel() {
        String code = """
                @MappedSuperclass class Account {
                    public Object label() { return SpringContext.getBean(Formatter.class).format(this); }
                }
                """;
        assertThat(RuleTests.check(new ManualBeanLookupRule(), code)).singleElement()
                .extracting(Violation::message).asString().contains("сущности");
    }

    @Test
    public void timeoutSettersBelongToAnIndividualConnection() {
        String code = """
                class Remote {
                    public void fetch(URL url) {
                        HttpURLConnection safe = (HttpURLConnection) url.openConnection();
                        safe.setReadTimeout(100);
                        safe.setConnectTimeout(500);
                        HttpURLConnection other = (HttpURLConnection) url.openConnection();
                        other.getInputStream();
                        HttpURLConnection configured = (HttpURLConnection) url.openConnection();
                        configure(configured);
                        configured.getInputStream();
                    }
                }
                """;
        assertThat(RuleTests.lines(new HttpClientWithoutTimeoutRule(), code)).containsExactly(6);
    }
}
