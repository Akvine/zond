package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedConfigPropertyRule;
import ru.akvine.zond.rules.codesmell.ValueWithoutDefaultRule;
import ru.akvine.zond.rules.logical.MissingConfigPropertyRule;
import ru.akvine.zond.rules.support.ValuePlaceholders;
import ru.akvine.zond.rules.support.binding.PropertyDefinitions;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ValueLookupPrecisionTest {
    public static final class Limits {
        @Value("${app.limits}")
        private List<Integer> values;

        public List<Integer> values() {
            return values;
        }
    }

    public StandardEnvironment environment(Map<String, Object> values) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("application", values));
        ConfigurationPropertySources.attach(env);
        return env;
    }

    public List<Integer> start(StandardEnvironment env) {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(env);
            context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance());
            PropertySourcesPlaceholderConfigurer placeholders = new PropertySourcesPlaceholderConfigurer();
            placeholders.setEnvironment(env);
            context.addBeanFactoryPostProcessor(placeholders);
            context.register(Limits.class);
            context.refresh();
            return context.getBean(Limits.class).values();
        }
    }

    public ConfigFile file(String name, String key) {
        return new ConfigFile(Path.of("src/main/resources/" + name), List.of(new ConfigProperty(key, "3", 1)));
    }

    @Test
    public void comparesTheIndexWithSpringForBothLookupDirections() {
        List<String> keys = List.of("max-count", "maxCount", "MaxCount", "max_count", "maxcount", "MAX_COUNT",
                "max--count", "max.count", "max_count[0]", "max-count[0]", "maxCount[0]", "max.count.limit",
                "maxCount.child", "max-count.child", "items[eu.west]", "items[eu-west]", "items.eu.west");
        for (String defined : keys) {
            ConfigFile config = file("application.yml", "app." + defined);
            StandardEnvironment env = environment(Map.of("app." + defined, "3"));
            ScanContext context = new ScanContext(Path.of("."), List.of(), List.of(config), List.of());
            PropertyDefinitions index = PropertyDefinitions.of(context);
            assertThat(PropertyDefinitions.of(context)).isSameAs(index);
            for (String variant : keys) {
                String requested = "app." + variant;
                boolean present = "3".equals(env.getProperty(requested));
                assertThat(index.files(requested, null).isEmpty()).as("%s reads %s", requested, defined)
                        .isEqualTo(!present);
                assertThat(ValuePlaceholders.isDefinedIn(requested, config)).isEqualTo(present);
            }
        }
    }

    @Test
    public void indexedValuesBindAsACollectionButDoNotDefineAPlaceholder() {
        StandardEnvironment env = environment(Map.of("app.limits[0]", "1", "app.limits[1]", "3"));
        assertThat(Binder.get(env).bind("app.limits", Bindable.listOf(Integer.class)).get()).containsExactly(1, 3);
        assertThatThrownBy(() -> start(env)).isInstanceOf(BeanCreationException.class)
                .hasStackTraceContaining("app.limits");
        assertThat(start(environment(Map.of("app.limits", "1,3")))).containsExactly(1, 3);
    }

    @Test
    public void checksConstantsAndProfilesWithoutCountingAnotherSpellingTwice() {
        SourceFile code = RuleTests.parse(Path.of("Settings.java"), """
                class Settings {
                    private static final String PLACE = "${shop.maxCount}";
                    @Value(PLACE) String limit;
                    @Value("${shop.max-count}") String other;
                    @Value("${shop.max_count}") String missing;
                    @Value("${shop.extra}") String scalar;
                }
                """);
        ScanContext context = new ScanContext(Path.of("."), List.of(code),
                List.of(file("application.properties", "shop.max-count"), file("application-prod.yaml", "shop.maxCount"),
                        file("application.yml", "shop.extra.child")), List.of());
        assertThat(new MissingConfigPropertyRule().checkContext(context)).extracting(Violation::line).containsExactly(5, 6);
        assertThat(new ValueWithoutDefaultRule().checkContext(context)).extracting(Violation::line).containsExactly(3);
    }

    @Test
    public void mandatoryFallbackIsCheckedOnlyWhenItsParentIsUnavailable() {
        StandardEnvironment env = environment(Map.of("app.enabled", "true"));
        assertThat(env.resolveRequiredPlaceholders("${app.enabled:${app.none}}")).isEqualTo("true");
        assertThat(env.resolveRequiredPlaceholders("${app.none:${app.enabled}}")).isEqualTo("true");
        assertThatThrownBy(() -> env.resolveRequiredPlaceholders("${app.other:${app.fallback:${app.none}}}"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("app.none");
        SourceFile code = RuleTests.parse(Path.of("Settings.java"), """
                class Settings {
                    @Value("${app.enabled:${app.none}}") String primary;
                    @Value("${app.none:${app.enabled}}") String backup;
                    @Value("${app.other:${app.fallback:${app.none}}}") String missing;
                    @Value("${app.other:${app.fallback:ok}}") String defaulted;
                    @Value("${app.other:${app.none}/${app.none}}") String twice;
                    @Value("${app.none}/${app.none}") String duplicate;
                }
                """);
        ScanContext context = new ScanContext(Path.of("."), List.of(code),
                List.of(file("application.properties", "app.enabled")), List.of());
        List<Violation> findings = new MissingConfigPropertyRule().checkContext(context);
        assertThat(findings).extracting(Violation::line).containsExactly(4, 6, 7);
        assertThat(findings.getFirst().message()).contains("app.none", "app.fallback");
        assertThat(new ValueWithoutDefaultRule().checkContext(context)).isEmpty();
    }

    @Test
    public void conditionsCanRequireASettingForTheBeanOrItsFactory() {
        SourceFile code = RuleTests.parse(Path.of("Settings.java"), """
                @ConditionalOnProperty(prefix = "app", name = "enabled")
                class Required { @Value("${app.enabled}") String enabled; }
                @ConditionalOnBooleanProperty(name = "app.enabled", matchIfMissing = true)
                class Optional { @Value("${app.enabled}") String enabled; }
                @ConditionalOnProperty(value = "app.enabled")
                @interface WhenEnabled {}
                @WhenEnabled
                class Meta { @Value("${app.enabled}") String enabled; }
                @Configuration
                class Factories {
                    @Bean @ConditionalOnProperty(prefix = "app.", name = {"limit", "enabled"})
                    public String client(@Value("${app.limit}") String limit) { return limit; }
                    @Bean @ConditionalOnProperty(name = "app.other")
                    public String other(@Value("${app.limit}") String limit) { return limit; }
                }
                """);
        ScanContext context = new ScanContext(Path.of("."), List.of(code),
                List.of(file("application.properties", "app.other")), List.of());
        assertThat(new MissingConfigPropertyRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(4, 14);
    }

    @Test
    public void adjacentLiteralAndDefaultsDoNotLeakIntoTheReport() {
        SourceFile code = RuleTests.parse(Path.of("Settings.java"), """
                class Settings {
                    @Value("internalMarker/${app.limit}/${app.name:defaultMarker}") String limit;
                }
                """);
        ScanContext context = new ScanContext(Path.of("."), List.of(code),
                List.of(file("application-prod.properties", "app.limit")), List.of());
        assertThat(new ValueWithoutDefaultRule().checkContext(context)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("app.limit").doesNotContain("internalMarker", "defaultMarker"));
    }

    @Test
    public void boundedNestingAndUnbalancedInputDoNotGenerateInventedReads() {
        String deep = "${missing:".repeat(1000) + "${app.inner}" + "}".repeat(1000);
        assertThat(ValuePlaceholders.required(deep, key -> false)).isEmpty();
        assertThat(ValuePlaceholders.required("${app.outer:${app.inner}", key -> false)).isEmpty();
        assertThat(ValuePlaceholders.required("\\${app.inner}", key -> false)).isEmpty();
    }

    @Test
    public void aKeyStoredAsDataNeedsAnActualSecondLookup() {
        StandardEnvironment env = environment(Map.of("app.names", "app.listed", "app.listed", "3"));
        String supplied = env.resolveRequiredPlaceholders("${app.names}");
        assertThat(supplied).isEqualTo("app.listed");
        assertThat(env.getProperty(supplied)).isEqualTo("3");
        ConfigFile config = new ConfigFile(Path.of("application.properties"), List.of(
                new ConfigProperty("app.names", "app.listed", 1), new ConfigProperty("app.listed", "3", 2)));
        for (String expression : List.of("names", "env.getProperty(names)",
                "env.getProperty(env.getRequiredProperty(\"app.names\"))",
                "env.getProperty(env.resolvePlaceholders(\"${app.names}\"))")) {
            SourceFile code = RuleTests.parse(Path.of("Settings.java"), """
                    import org.springframework.core.env.Environment;
                    class Settings {
                        @Value("${app.names}") String names;
                        public String selected(Environment env) {
                            return %s;
                        }
                    }
                    """.formatted(expression));
            ScanContext context = new ScanContext(Path.of("."), List.of(code), List.of(config), List.of());
            List<Violation> issues = new UnusedConfigPropertyRule().checkContext(context);
            if (expression.equals("names")) {
                assertThat(issues).extracting(Violation::line).containsExactly(2);
            } else {
                assertThat(issues).as(expression).isEmpty();
            }
        }
    }
}
