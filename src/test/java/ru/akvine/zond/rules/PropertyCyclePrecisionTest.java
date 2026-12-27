package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import ru.akvine.zond.rules.logical.CircularPropertyReferenceRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class PropertyCyclePrecisionTest {
    private static final String CONFIG = """
            @@application.properties
            api.host=${api.address}
            api.address=https://${api.region}.${api.host}/v1
            api.region=west
            """;

    @Test
    public void actualSpringResolverRejectsCycleInCompositeStringAndResolvesFallbackLazily() {
        MutablePropertySources sources = new MutablePropertySources();
        sources.addFirst(new MapPropertySource("config", Map.of(
                "api.host", "${api.address}", "api.address", "https://${api.region}.${api.host}/v1", "api.region", "west")));
        PropertySourcesPropertyResolver resolver = new PropertySourcesPropertyResolver(sources);
        assertThatThrownBy(() -> resolver.resolveRequiredPlaceholders("${api.host}"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(resolver.resolveRequiredPlaceholders("${api.region:${api.host}}")).isEqualTo("west");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "@Service class Client { public Client(@Value(\"${api.host}\") String url) {} }",
            "@Service class Client { @Value(\"https://${api.host}/prices\") String url; }",
            "@Configuration class Client { @Bean public Api api(@Value(\"${api.host}\") String url) { return new Api(url); } }",
            "@Service class Client { @Autowired public void url(@Value(\"${api.host}\") String url) {} }",
            "@Service class Client { @Value(\"${api.region}-${api.host}\") String url; }",
            "@Service class Client { public void call(Environment env) { env.getRequiredProperty(\"api.host\"); } }",
            "@Service class Client { @Value(value=\"${api.host:local}\") String url; }"
    })
    public void followsRequiredReferenceFromARealReader(String code) {
        String project = code + "\n" + CONFIG;
        assertThat(new CircularPropertyReferenceRule().checkContext(sample(project)))
                .singleElement().satisfies(issue -> assertThat(issue.message())
                        .contains("api.host", "api.address").doesNotContain("https://"));
        assertThat(new CircularPropertyReferenceRule().checkContext(sample(
                project.replace(".${api.host}/v1", ".example/v1")))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "@Service class Client { @Value(\"${api.region:${api.host}}\") String region; }",
            "@Service class Client { @Value(\"${api.region}-${api.region}\") String region; }",
            "@Service @Profile(\"dev\") class Client { @Value(\"${api.host}\") String url; }",
            "@Service class Client { @Value(\"${api.host}\") static String ignored; }",
            "@Service class Client { public void call(@Value(\"${api.host}\") String ignored) {} }",
            "import app.Value; @Service class Client { @Value(\"${api.host}\") String ignored; }",
            "class Client { @Value(\"${api.host}\") String url; }",
            "@Component class Client { @Value(\"${api.region}\") String url; }"
    })
    public void unusedDefaultsInactiveBeansAndNamesakesAreIgnored(String code) {
        assertThat(new CircularPropertyReferenceRule().checkContext(
                sample(code + "\n" + CONFIG + "spring.profiles.active=prod\n"))).isEmpty();
    }

    @Test
    public void honoursOverrideInActiveProfile() {
        String code = "@Service class Client { @Value(\"${api.host}\") String host; }\n" + CONFIG
                + "spring.profiles.active=prod\n@@application-prod.properties\napi.host=localhost\n";
        assertThat(new CircularPropertyReferenceRule().checkContext(sample(code))).isEmpty();
    }
}
