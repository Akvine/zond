package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.ValueWithoutDefaultRule;
import ru.akvine.zond.rules.support.SpringConditions;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SpringProfilePrecisionTest {
    private static final ConfigFile PROD = new ConfigFile(Path.of("src/main/resources/application-prod.properties"),
            List.of(new ConfigProperty("sample.channel", "orders", 1)));

    @Profile("prod")
    public static final class Production {
        @Value("${sample.channel}")
        private String channel;
    }

    @Profile("dev")
    public static final class Development {
        @Value("${sample.channel}")
        private String channel;
    }

    public String start(String profile) {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles(profile);
            context.getEnvironment().getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            context.getEnvironment().getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
            if ("prod".equals(profile)) {
                context.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource("application-prod", Map.of("sample.channel", "orders")));
            }
            PropertySourcesPlaceholderConfigurer configurer = new PropertySourcesPlaceholderConfigurer();
            configurer.setEnvironment(context.getEnvironment());
            context.addBeanFactoryPostProcessor(configurer);
            context.register(Production.class, Development.class);
            context.refresh();
            return context.getBean(Production.class).channel;
        }
    }

    public List<Integer> lines(String source, ConfigFile... files) {
        SourceFile client = RuleTests.parse(Path.of("Client.java"), source);
        ScanContext context = new ScanContext(Path.of("."), List.of(client), List.of(files), List.of());
        return new ValueWithoutDefaultRule().checkContext(context).stream().map(Violation::line).toList();
    }

    @Test
    public void actualSpringStartsOnlyWithTheProfileThatProvidesTheKey() {
        assertThat(start("prod")).isEqualTo("orders");
        assertThatThrownBy(() -> start("dev")).isInstanceOf(BeanCreationException.class)
                .hasStackTraceContaining("sample.channel");
        assertThat(lines("""
                @Component @Profile("prod") class ProdClient {
                    @Value("${sample.channel}") String channel;
                }
                @Component @Profile("dev") class DevClient {
                    @Value("${sample.channel}") String channel;
                }
                """, PROD)).containsExactly(5);
    }

    @Test
    public void reportDistinguishesLocalEvidenceFromExternalConfiguration() {
        SourceFile client = RuleTests.parse(Path.of("Client.java"), """
                @Profile("dev") class Client { @Value("${sample.channel}") String channel; }
                """);
        ScanContext context = new ScanContext(Path.of("."), List.of(client), List.of(PROD), List.of());
        List<Violation> findings = new ValueWithoutDefaultRule().checkContext(context);
        assertThat(findings).hasSize(1);
        assertThat(findings.getFirst().message())
                .contains("В проверенных файлах", "application-prod.properties", "внешние источники")
                .doesNotContain("приложение не запустится");
    }

    @Test
    public void coverageRequiresEveryAlternativeAndHonoursBeanMethodConditions() {
        ConfigFile stage = new ConfigFile(Path.of("src/main/resources/application-stage.yml"), PROD.properties());
        String code = """
                @Profile("prod & !test") class A { @Value("${sample.channel}") String c; }
                @Profile({"prod","stage"}) class B { @Value("${sample.channel}") String c; }
                @Profile("!dev") class C { @Value("${sample.channel}") String c; }
                @Profile("prod | dev") @Configuration class D {
                    @Bean @Profile("!dev") Object x(@Value("${sample.channel}") String c) { return c; }
                    @Bean Object y(@Value("${sample.channel}") String c) { return c; }
                }
                @Profile(EXTERNAL) class E { @Value("${sample.channel}") String c; }
                """;
        assertThat(lines(code, PROD)).containsExactly(2, 3, 6, 8);
        assertThat(lines(code, stage, PROD)).containsExactly(3, 6, 8);
    }

    @Test
    public void onlyRequiredConditionalPropertiesProveThatInjectionCanSucceed() {
        assertThat(lines("""
                @ConditionalOnProperty(prefix="sample",name="channel")
                class Required { @Value("${sample.channel}") String channel; }
                @ConditionalOnProperty(name="sample.channel",matchIfMissing=true)
                class Optional { @Value("${sample.channel}") String channel; }
                @ConditionalOnProperty(name="unrelated")
                class Other { @Value("${sample.channel}") String channel; }
                @Profile("prod") class TestOnly { @Value("${sample.channel}") String channel; }
                """, new ConfigFile(Path.of("src/test/resources/application-prod.properties"), PROD.properties())))
                .containsExactly(4, 6, 7);
    }

    @Test
    public void missingInputDoesNotMaskAnotherFalseCondition() {
        ConfigFile settings = new ConfigFile(Path.of("application.properties"),
                List.of(new ConfigProperty("sample.enabled", "false", 1)));
        SourceFile client = RuleTests.parse(Path.of("Conditional.java"), """
                @ConditionalOnProperty(prefix="sample",name={"unknown","enabled"}) class Both {}
                @ConditionalOnBooleanProperty(name="sample.enabled") class Enabled {}
                @ConditionalOnBooleanProperty(name="sample.enabled",havingValue=false) class Disabled {}
                @ConditionalOnBooleanProperty(name="sample.external") class External {}
                """);
        SpringConditions conditions = SpringConditions.of(new ScanContext(Path.of("."), List.of(client),
                List.of(settings), List.of()));
        assertThat(conditions.match(client.unit().getType(0))).isEqualTo(SpringConditions.Match.NO);
        assertThat(conditions.match(client.unit().getType(1))).isEqualTo(SpringConditions.Match.NO);
        assertThat(conditions.match(client.unit().getType(2))).isEqualTo(SpringConditions.Match.YES);
        assertThat(conditions.match(client.unit().getType(3))).isEqualTo(SpringConditions.Match.UNKNOWN);
        assertThat(lines("""
                @foreign.Profile("prod") class Other { @Value("${sample.channel}") String channel; }
                @ConditionalOnBooleanProperty(name="sample.enabled")
                class Enabled { @Value("${sample.enabled}") boolean enabled; }
                """, PROD, new ConfigFile(Path.of("application-dev.properties"), settings.properties())))
                .containsExactly(1);
    }

    @Test
    public void activeGroupUsesItsOwnOverridesAndRejectsOtherProfiles() {
        ConfigFile common = new ConfigFile(Path.of("application.properties"), List.of(
                new ConfigProperty("spring.profiles.active", "cluster", 1),
                new ConfigProperty("spring.profiles.group.cluster[0]", "dev", 2),
                new ConfigProperty("spring.profiles.group.dev[0]", "cluster", 3),
                new ConfigProperty("sample.channel", "fallback", 4)));
        ConfigFile dev = new ConfigFile(Path.of("application-dev.properties"),
                List.of(new ConfigProperty("sample.channel", "test", 1)));
        SourceFile client = RuleTests.parse(Path.of("Client.java"), """
                @Profile("dev") @ConditionalOnProperty(name="sample.channel",havingValue="test") class Client {}
                @Profile("prod") class Other {}
                @ConditionalOnProperty(name="sample.channel",havingValue="orders") class OrderClient {}
                """);
        SpringConditions active = SpringConditions.of(new ScanContext(Path.of("."), List.of(client),
                List.of(PROD, dev, common), List.of()));
        assertThat(active.match(client.unit().getType(0))).isEqualTo(SpringConditions.Match.YES);
        assertThat(active.match(client.unit().getType(1))).isEqualTo(SpringConditions.Match.NO);
        assertThat(active.match(client.unit().getType(2))).isEqualTo(SpringConditions.Match.NO);

        SpringConditions unknown = SpringConditions.of(new ScanContext(Path.of("."), List.of(client),
                List.of(PROD), List.of()));
        assertThat(unknown.match(client.unit().getType(2))).isEqualTo(SpringConditions.Match.UNKNOWN);
    }
}
